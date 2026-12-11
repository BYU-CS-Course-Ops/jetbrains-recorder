package recorder

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.test.assertEquals

class InlineCompletionSettingsAccessTest {
    class LegacyState(var enable: Boolean = true, var unrelated: String = "keep")
    class LegacySettings(var settingsState: LegacyState = LegacyState())
    class SettingsFixture {
        private var enabled = true

        fun isCompletionEnabled(): Boolean = enabled
        fun setCompletionEnabled(value: Boolean) { enabled = value }
        fun getUpdateFlow(): Any = error("Internal update flow must not be accessed")
    }

    @Test
    fun `methods use the actual service class when another loader defines the same name`() {
        val lookupClass = SettingsFixture::class.java
        val resource = "/${lookupClass.name.replace('.', '/')}.class"
        val bytes = checkNotNull(javaClass.getResourceAsStream(resource)).use { it.readBytes() }
        val loader = object : ClassLoader(lookupClass.classLoader) {
            fun defineServiceClass(): Class<*> = defineClass(lookupClass.name, bytes, 0, bytes.size)
        }
        val serviceClass = loader.defineServiceClass()
        val service = serviceClass.getConstructor().newInstance()
        assertNotSame(lookupClass, serviceClass)
        // Reproduce the receiver mismatch reported by modular PyCharm before testing the fix.
        assertFailsWith<IllegalArgumentException> {
            lookupClass.getMethod("isCompletionEnabled").invoke(service)
        }

        val access = InlineCompletionSettingsAccess(service)
        assertTrue(access.read())
        access.write(false)
        assertFalse(access.read())
        access.write(true)
        assertTrue(access.read())
    }

    @Test
    fun `missing settings API is rejected for the guard to skip silently`() {
        assertFailsWith<NoSuchMethodException> { InlineCompletionSettingsAccess(Any()) }
    }

    @Test
    fun `older API disables the actual preference and restores either original value`() {
        for (original in listOf(false, true)) {
            val service = LegacySettings(LegacyState(original))
            var saved: Boolean? = null
            val guard = InlineCompletionGuard(
                savedOriginal = { saved },
                saveOriginal = { saved = it },
                changed = {},
                silentFailures = true,
                settingsProvider = {
                    InlineCompletionSettingsAccess.find(allowLegacy = true) { name ->
                        if (name.endsWith(".MLCompletionSettings")) Any() else service
                    }
                },
                monitor = { AutoCloseable {} }
            )
            guard.start()
            assertFalse(service.settingsState.enable)
            guard.stop()
            assertEquals(original, service.settingsState.enable)
            assertEquals("keep", service.settingsState.unrelated)
        }
    }

    @Test
    fun `legacy adapter reads current state after the IDE replaces it`() {
        val service = LegacySettings()
        val access = InlineCompletionSettingsAccess.find(allowLegacy = true) { name ->
            if (name.endsWith(".MLCompletionSettings")) Any() else service
        }
        val oldState = service.settingsState
        service.settingsState = LegacyState()
        access.write(false)
        assertFalse(access.read())
        assertFalse(service.settingsState.enable)
        assertTrue(oldState.enable)
    }

    @Test
    fun `legacy path prefers the current boolean API when available`() {
        val service = SettingsFixture()
        val lookedUp = mutableListOf<String>()
        val access = InlineCompletionSettingsAccess.find(allowLegacy = true) { name ->
            lookedUp.add(name)
            check(name.endsWith(".MLCompletionSettings"))
            service
        }
        access.write(false)
        assertFalse(service.isCompletionEnabled())
        assertEquals(1, lookedUp.size)
    }

    @Test
    fun `modern IDEs never fall back to the legacy state API`() {
        val lookedUp = mutableListOf<String>()
        assertFailsWith<NoSuchMethodException> {
            InlineCompletionSettingsAccess.find(allowLegacy = false) { name ->
                lookedUp.add(name)
                Any()
            }
        }
        assertEquals(1, lookedUp.size)
        assertTrue(lookedUp.single().endsWith(".MLCompletionSettings"))
    }
}
