package recorder

import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.PluginDescriptor
import com.intellij.openapi.extensions.PluginId
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.Timer

/**
 * Version-specific public APIs only. Reflection keeps the 2026.3 consent API optional on older
 * IDEs; it must never be used to invoke APIs marked Internal on the running platform.
 */
internal object PublicPluginApi {
    private val baseline: Int get() = ApplicationInfo.getInstance().build.baselineVersion

    fun supportsAutomaticDisable(): Boolean = pluginApiGeneration(baseline) == PluginApiGeneration.CONSENT

    fun isLoaded(id: String): Boolean = if (baseline >= 262) {
        detailsBoolean("isLoaded", id)
    } else {
        legacyLoadedDescriptors().any { it.pluginId.idString == id }
    }

    fun isDisabled(id: String): Boolean = if (baseline >= 262) {
        detailsBoolean("isDisabled", id)
    } else {
        // PluginManager's legacy facade is public only before 2026.2. Never call it on 262+.
        val disabled = legacyManager().getMethod("getDisabledPlugins").invoke(null) as Collection<*>
        id in disabled
    }

    private fun detailsBoolean(method: String, id: String): Boolean {
        val type = Class.forName("com.intellij.ide.plugins.PluginDetailsService")
        val service = type.getMethod("getInstance").invoke(null)
        return type.getMethod(method, PluginId::class.java).invoke(service, PluginId.getId(id)) as Boolean
    }

    private fun legacyManager(): Class<*> {
        check(baseline < 262) { "Legacy plugin metadata is not public on this IDE" }
        return Class.forName("com.intellij.ide.plugins.PluginManager")
    }

    private fun legacyLoadedDescriptors(): List<PluginDescriptor> {
        val plugins = legacyManager().getMethod("getLoadedPlugins").invoke(null) as Collection<*>
        return plugins.filterIsInstance<PluginDescriptor>()
    }

    fun disable(plugins: List<RecordingPlugin>): CompletableFuture<Boolean> {
        check(supportsAutomaticDisable()) { "This IDE requires manual plugin disabling" }
        // Request each permission separately. If any request is denied or fails, do not restart.
        return plugins.fold(CompletableFuture.completedFuture(true)) { previous, plugin ->
            previous.thenCompose { success ->
                if (!success) CompletableFuture.completedFuture(false)
                else disableOne(plugin)
            }
        }
    }

    private fun disableOne(plugin: RecordingPlugin): CompletableFuture<Boolean> {
        if (isDisabled(plugin.id)) return CompletableFuture.completedFuture(true)
        val requestType = Class.forName("com.intellij.openapi.updateSettings.DisablePluginRequest")
        val request = requestType.getConstructor(PluginId::class.java, String::class.java).newInstance(
            PluginId.getId(plugin.id), "This AI plugin must be disabled before the Code Recorder can start."
        )
        val actionType = Class.forName("com.intellij.openapi.updateSettings.PluginManagementAction")
        return withPermission(request) { action ->
            actionType.getMethod("apply").invoke(action)
        }.thenCompose { awaitDisabled(plugin.id) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> withPermission(request: Any, action: (Any) -> T): CompletableFuture<T> {
        val requestInterface = Class.forName("com.intellij.ide.plugins.PluginPermissionRequest")
        val shim = Class.forName("com.intellij.ide.plugins.PluginPermissionJavaShim")
        // The public Java shim identifies this plugin from the calling stack and shows the IDE's
        // permission dialog. No internal enabler, descriptor lookup, or settings file is accessed.
        return shim.getMethod("withPermission", requestInterface, Function1::class.java)
            .invoke(null, request, action) as CompletableFuture<T>
    }

    private fun awaitDisabled(id: String): CompletableFuture<Boolean> {
        // apply() schedules the IDE operation; returning from it does not mean it finished.
        val result = CompletableFuture<Boolean>()
        ApplicationManager.getApplication().invokeLater {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            lateinit var timer: Timer
            timer = Timer(100) {
                try {
                    if (ApplicationManager.getApplication().isDisposed) result.complete(false)
                    else if (isDisabled(id)) result.complete(true)
                    else if (System.nanoTime() >= deadline) result.complete(false)
                } catch (e: Exception) {
                    result.completeExceptionally(e)
                } catch (e: LinkageError) {
                    result.completeExceptionally(e)
                }
                if (result.isDone) timer.stop()
            }
            timer.start()
        }
        return result
    }
}

internal enum class PluginApiGeneration { LEGACY, READ_ONLY, CONSENT }

internal fun pluginApiGeneration(baseline: Int): PluginApiGeneration = when {
    baseline >= 263 -> PluginApiGeneration.CONSENT
    baseline >= 262 -> PluginApiGeneration.READ_ONLY
    else -> PluginApiGeneration.LEGACY
}
