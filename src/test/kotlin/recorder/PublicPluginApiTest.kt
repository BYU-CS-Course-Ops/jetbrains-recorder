package recorder

import kotlin.test.Test
import kotlin.test.assertEquals

class PublicPluginApiTest {
    @Test
    fun `legacy metadata API is confined to builds before it became internal`() {
        assertEquals(PluginApiGeneration.LEGACY, pluginApiGeneration(251))
        assertEquals(PluginApiGeneration.LEGACY, pluginApiGeneration(261))
        assertEquals(PluginApiGeneration.READ_ONLY, pluginApiGeneration(262))
    }

    @Test
    fun `automatic disabling requires the public permission API in 263 or later`() {
        assertEquals(PluginApiGeneration.CONSENT, pluginApiGeneration(263))
        assertEquals(PluginApiGeneration.CONSENT, pluginApiGeneration(271))
    }
}
