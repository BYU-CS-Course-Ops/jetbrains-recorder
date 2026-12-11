package recorder

/**
 * Resolve methods on the returned service, not the lookup class. Modular IDEs can load the same
 * class name in both a plugin loader and a content-module loader; their Class objects differ.
 */
internal class InlineCompletionSettingsAccess private constructor(private val service: Any, legacy: Boolean) {
    constructor(service: Any) : this(service, legacy = false)

    private val serviceClass = service.javaClass
    private val stateGetter = if (legacy) serviceClass.getMethod("getSettingsState") else null
    private val targetClass = target().javaClass
    private val getter = targetClass.getMethod(if (legacy) "getEnable" else "isCompletionEnabled")
    private val setter = targetClass.getMethod(
        if (legacy) "setEnable" else "setCompletionEnabled", Boolean::class.javaPrimitiveType
    )
    // Only the public boolean accessors are used. The update-flow property is internal; polling
    // in InlineCompletionGuard verifies the preference without relying on that property.

    // Settings can replace their state on Apply or migration. Resolve the current state each time
    // rather than modifying a stale object that the IDE no longer uses.
    private fun target(): Any = stateGetter?.invoke(service) ?: service

    fun read(): Boolean = getter.invoke(target()) as Boolean

    fun write(value: Boolean) {
        setter.invoke(target(), value)
    }

    companion object {
        fun find(allowLegacy: Boolean, service: (String) -> Any): InlineCompletionSettingsAccess {
            if (!allowLegacy) return InlineCompletionSettingsAccess(service(ML_SETTINGS))
            try {
                return InlineCompletionSettingsAccess(service(ML_SETTINGS))
            } catch (_: Exception) {
                // Older Full Line bundles have the ML service but lack its boolean accessors.
            } catch (_: LinkageError) {
                // An unavailable optional service must not prevent trying the older public API.
            }
            return InlineCompletionSettingsAccess(service(FULL_LINE_SETTINGS), legacy = true)
        }

        private const val ML_SETTINGS = "com.intellij.ml.inline.completion.impl.configuration.MLCompletionSettings"
        private const val FULL_LINE_SETTINGS = "org.jetbrains.completion.full.line.settings.FullLineSettings"
    }
}
