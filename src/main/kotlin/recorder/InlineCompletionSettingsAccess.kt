package recorder

/**
 * Resolve methods on the returned service, not the lookup class. Modular IDEs can load the same
 * class name in both a plugin loader and a content-module loader; their Class objects differ.
 */
internal class InlineCompletionSettingsAccess(private val service: Any) {
    private val serviceClass = service.javaClass
    private val getter = serviceClass.getMethod("isCompletionEnabled")
    private val setter = serviceClass.getMethod("setCompletionEnabled", Boolean::class.javaPrimitiveType)
    // Only the public boolean accessors are used. The update-flow property is internal; polling
    // in InlineCompletionGuard verifies the preference without relying on that property.

    fun read(): Boolean = getter.invoke(service) as Boolean

    fun write(value: Boolean) {
        setter.invoke(service, value)
    }
}
