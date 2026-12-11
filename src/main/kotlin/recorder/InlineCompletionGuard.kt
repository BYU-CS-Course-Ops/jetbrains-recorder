package recorder

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.ProjectManager
import javax.swing.Timer

/**
 * Optional bridge to the bundled Full Line plugin. No implementation classes are linked at load
 * time, so an absent or incompatible completion plugin cannot prevent the recorder from loading.
 * Checks normally run on the event dispatch thread. Lifecycle operations are serialized with
 * checks because application disposal can run on another thread.
 */
internal class InlineCompletionGuard(
    private val savedOriginal: () -> Boolean?,
    private val saveOriginal: (Boolean?) -> Unit,
    private val changed: (SettingChange) -> Unit,
    private val settingsProvider: () -> InlineCompletionSettingsAccess = ::findSettings,
    private val warning: (() -> Unit)? = null,
    private val silentFailures: Boolean = false,
    private val monitor: (() -> Unit) -> AutoCloseable = { check ->
        val timer = Timer(1000) { check() }.apply { start() }
        AutoCloseable { timer.stop() }
    }
) {
    private val logger = Logger.getInstance(InlineCompletionGuard::class.java)
    private var policy: InlineCompletionPolicy? = null
    private var monitoring: AutoCloseable? = null
    private var running = false
    private var warned = false
    private var generation = 0

    @Synchronized
    fun start() {
        if (running) return
        running = true
        warned = false
        generation++
        verify()
        // Also re-check after plugin initialization/migrations and recover from a transient failure.
        val sessionGeneration = generation
        monitorOperation { monitoring = monitor { verify(sessionGeneration) } }
    }

    @Synchronized
    private fun verify(expectedGeneration: Int = generation) {
        if (!running || expectedGeneration != generation) return
        attempt {
            if (policy == null) connect()
            policy?.check()
        }
    }

    private fun connect() {
        // The plugin, service, or reflective setting API may be absent (including when Full Line
        // is disabled). Skip silently and allow a later periodic check to retry the lookup.
        val access = try {
            settingsProvider()
        } catch (_: Exception) {
            return
        } catch (_: LinkageError) {
            return
        }
        val newPolicy = InlineCompletionPolicy(
            read = access::read,
            write = access::write,
            savedOriginal = savedOriginal,
            saveOriginal = saveOriginal,
            changed = changed
        )
        policy = newPolicy
        newPolicy.start()
    }

    @Synchronized
    fun stop() {
        running = false
        generation++
        monitorOperation { monitoring?.close() }
        monitoring = null
        attempt { policy?.stop() }
        policy = null
    }

    private fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            reportFailure(e)
        } catch (e: LinkageError) {
            reportFailure(e)
        }
    }

    private fun reportFailure(error: Throwable) {
        if (silentFailures) return
        if (warned) return
        warned = true
        logger.warn("Unable to control or verify inline completion settings", error)
        if (warning != null) {
            warning.invoke()
            return
        }
        // Disposal can invoke this off the EDT; do not create UI on the disposing thread.
        val sessionGeneration = generation
        ApplicationManager.getApplication().invokeLater { showWarning(sessionGeneration) }
    }

    private fun monitorOperation(action: () -> Unit) {
        if (silentFailures) attempt(action) else action()
    }

    @Synchronized
    private fun showWarning(expectedGeneration: Int) {
        if (generation != expectedGeneration) return
        if (ApplicationManager.getApplication().isUnitTestMode ||
            ApplicationManager.getApplication().isDisposed
        ) return
        val project = ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed }
        NotificationGroupManager.getInstance()
            .getNotificationGroup("CodeRecorder.Settings")
            .createNotification(
                "Check inline code completion settings",
                "The recorder was unable to verify whether inline code completion was turned off. " +
                    "While recording, please open Settings → Editor → General → Code Completion → Inline " +
                    "and uncheck ‘Enable inline completion using language models’. " +
                    "If recording has stopped, check and restore your preferred setting manually.",
                NotificationType.WARNING
            )
            .addAction(NotificationAction.createSimple("Open Inline Completion Settings") {
                ShowSettingsUtil.getInstance().showSettingsDialog(
                    project,
                    { configurable ->
                        (configurable as? SearchableConfigurable)?.id == "editor.preferences.completion.inline"
                    },
                    null
                )
            })
            .notify(project)
    }

    companion object {
        private fun findSettings(): InlineCompletionSettingsAccess {
            // The declared optional dependency exposes Full Line's public setting accessors.
            // Use our own class loader instead of looking up another plugin's private descriptor.
            val loader = InlineCompletionGuard::class.java.classLoader
            return InlineCompletionSettingsAccess.find(
                allowLegacy = !PublicPluginApi.supportsAutomaticDisable()
            ) { className ->
                val settingsClass = loader.loadClass(className)
                ApplicationManager.getApplication().getService(settingsClass)
                    ?: error("Inline completion settings service is unavailable")
            }
        }
    }
}
