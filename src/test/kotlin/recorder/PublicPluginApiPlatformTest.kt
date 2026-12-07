package recorder

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class PublicPluginApiPlatformTest : BasePlatformTestCase() {
    fun testLegacyPublicMetadataDistinguishesLoadedAndAbsentPlugins() {
        assertTrue(PublicPluginApi.isLoaded("com.intellij"))
        assertFalse(PublicPluginApi.isLoaded("edu.byu.cs.courseops.missing-test-plugin"))
        assertFalse(PublicPluginApi.isDisabled("edu.byu.cs.courseops.missing-test-plugin"))
        assertFalse(PublicPluginApi.supportsAutomaticDisable())
    }
}
