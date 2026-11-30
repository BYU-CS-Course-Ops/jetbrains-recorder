package recorder

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBLabel
import java.util.concurrent.CompletableFuture
import javax.swing.JComponent

/** Checks application-wide plugin prerequisites before any recording listeners or writers start. */
internal class RecordingPluginGuard(
    private val isEnabled: (String) -> Boolean = PublicPluginApi::isLoaded,
    private val isDisabled: (String) -> Boolean = PublicPluginApi::isDisabled,
    private val confirmDisable: (List<RecordingPlugin>) -> Boolean = ::showDisableDialog,
    private val disable: (List<RecordingPlugin>) -> CompletableFuture<Boolean> = PublicPluginApi::disable,
    private val supportsAutomaticDisable: () -> Boolean = PublicPluginApi::supportsAutomaticDisable,
    private val showManualDisable: (List<RecordingPlugin>) -> Unit = ::showManualDisableDialog,
    private val canRestart: () -> Boolean = { ApplicationManager.getApplication().isRestartCapable },
    private val restart: () -> Unit = { ApplicationManager.getApplication().restart() },
    private val showError: (String) -> Unit = ::showErrorDialog,
    private val onUiThread: (() -> Unit) -> Unit = { action ->
        val application = ApplicationManager.getApplication()
        if (!application.isDisposed) {
            if (application.isDispatchThread) action() else application.invokeLater {
                if (!application.isDisposed) action()
            }
        }
    }
) {
    private val logger = Logger.getInstance(RecordingPluginGuard::class.java)
    private val awaitingRestart = mutableSetOf<String>()
    private var disabling = false

    /**
     * Must run on the EDT. A restart never allows recording in this process: disabled plugins may
     * still be loaded until shutdown. beforeRestart preserves the recording preference for resume.
     */
    fun canStart(beforeRestart: () -> Unit): Boolean {
        if (disabling) return false
        return try {
            // Some IDEs retain Full Line in the loaded plugin set even when Plugins shows it disabled.
            // Respect the saved state except for changes we requested in this process. Pending IDs
            // disappear on relaunch, avoiding another restart prompt for already disabled plugins.
            val enabled = BLOCKED_PLUGINS.filter {
                it.id in awaitingRestart || (isEnabled(it.id) && !isDisabled(it.id))
            }
            if (enabled.isEmpty()) {
                true
            } else {
                if (!supportsAutomaticDisable()) {
                    showManualDisable(enabled)
                } else if (confirmDisable(enabled)) {
                    if (!canRestart()) {
                        showError("The IDE cannot restart automatically. Disable the listed plugins in Settings → Plugins, " +
                            "restart the IDE manually, then start the Code Recorder again.")
                    } else {
                        disabling = true
                        // Permission is requested per plugin, so a later denial may leave earlier
                        // changes pending. Keep all requested plugins blocked until a restart.
                        awaitingRestart.addAll(enabled.map { it.id })
                        disable(enabled).whenComplete { saved, error ->
                            onUiThread {
                                finishDisabling(saved == true, error, beforeRestart)
                            }
                        }
                    }
                }
                false
            }
        } catch (e: Exception) {
            reportFailure(e)
            false
        } catch (e: LinkageError) {
            reportFailure(e)
            false
        }
    }

    private fun finishDisabling(saved: Boolean, error: Throwable?, beforeRestart: () -> Unit) {
        disabling = false
        try {
            if (error != null) {
                reportFailure(error)
            } else if (!saved) {
                showError("The plugin changes were not completed. Recording has not started. " +
                    "Disable the listed plugins in Settings → Plugins and restart the IDE before trying again.")
            } else {
                beforeRestart()
                restart()
            }
        } catch (e: Exception) {
            reportFailure(e)
        } catch (e: LinkageError) {
            reportFailure(e)
        }
    }

    private fun reportFailure(error: Throwable) {
        disabling = false
        logger.warn("Unable to check or disable AI plugins before recording", error)
        showError("The Code Recorder could not check or disable the AI plugins. Recording has not started. " +
            "Check Air and Full Line Code Completion in Settings → Plugins and restart the IDE before trying again.")
    }

    companion object {
        val BLOCKED_PLUGINS = listOf(
            RecordingPlugin("com.intellij.air", "Air"),
            RecordingPlugin("org.jetbrains.completion.full.line", "Full Line Code Completion")
        )

        private fun showDisableDialog(plugins: List<RecordingPlugin>): Boolean {
            return DisablePluginsDialog(plugins, automatic = true).showAndGet()
        }

        private fun showManualDisableDialog(plugins: List<RecordingPlugin>) {
            if (DisablePluginsDialog(plugins, automatic = false).showAndGet()) {
                ShowSettingsUtil.getInstance().showSettingsDialog(null, "Plugins")
            }
        }

        private fun showErrorDialog(message: String) {
            val project = ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed }
            Messages.showErrorDialog(project, message, "Code Recorder Cannot Start")
        }
    }
}

/** DialogWrapper provides a centered IDE modal, including on macOS where Messages can use sheets. */
private class DisablePluginsDialog(
    private val plugins: List<RecordingPlugin>,
    private val automatic: Boolean
) :
    DialogWrapper(null as Project?, false, IdeModalityType.IDE) {
    init {
        title = "Disable AI Plugins to Start Recording"
        setOKButtonText(if (automatic) "Disable and Restart" else "Open Plugins Settings")
        setCancelButtonText("Cancel")
        init()
    }

    override fun createCenterPanel(): JComponent {
        val ideName = ApplicationNamesInfo.getInstance().fullProductName
        val names = plugins.joinToString("") { "<li>${it.name}</li>" }
        val instructions = if (automatic) {
            "Allow $ideName to disable these plugins when its permission dialogs appear. " +
                "The IDE will restart after the changes are applied.<br><br>" +
                "Recording will start after the restart. Cancel leaves recording stopped."
        } else {
            "Disable these plugins in Settings → Plugins and restart $ideName before starting recording.<br><br>" +
                "Recording has not started."
        }
        return JBLabel(
            "<html><body style='width: 380px'>" +
                "The following enabled plugins must be disabled for the Code Recorder to work:" +
                "<ul>$names</ul>" +
                instructions +
                "</body></html>"
        )
    }
}

internal data class RecordingPlugin(val id: String, val name: String)
