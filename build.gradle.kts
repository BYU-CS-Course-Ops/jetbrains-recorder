plugins {
    id("org.jetbrains.kotlin.jvm") version "2.1.10"
    id("org.jetbrains.intellij.platform") version "2.13.1"
}

group = "edu.byu.cs.courseops"
version = "2026-12-11.1"

kotlin {
    jvmToolchain(21)
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

// Configure IntelliJ Platform Gradle Plugin
// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    testImplementation(kotlin("test-junit"))

    intellijPlatform {
        create("IC", "2025.1")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginConfiguration {
        name = "BYU CS Code Recorder"

        description = """
            Automatically records code changes in your projects. The plugin captures every edit,
            deletion, and modification to files without recording your screen. Recording starts
            automatically on IDE startup and provides visual feedback with a bright green
            indicator when edits are recorded.
        """.trimIndent()

        ideaVersion {
            sinceBuild = "251"
        }

        changeNotes = """
            <ul>
              <li>On IDEs before 2026.3, allow recording without disabling the Full Line plugin or restarting the IDE</li>
              <li>Try the appropriate inline-completion setting, disable and verify it before recording, and restore its original value when recording stops</li>
              <li>Support the older Full Line settings API when the newer boolean accessors are unavailable</li>
              <li>Continue silently if an older IDE cannot provide, change, verify, or restore its completion setting</li>
              <li>Preserve the existing permission-based AI plugin disabling, restart, and resume flow on IDEs 2026.3 and newer</li>
            </ul>
        """.trimIndent()
    }
    pluginVerification {
        failureLevel = listOf(
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.INTERNAL_API_USAGES,
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.MISSING_DEPENDENCIES,
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.INVALID_PLUGIN
        )
        ides {
            recommended()
        }
    }
    publishing {
        token = providers.environmentVariable("JETBRAINS_MARKETPLACE_TOKEN")
    }
    signing {
        certificateChain = providers.environmentVariable("JETBRAINS_CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("JETBRAINS_PRIVATE_KEY")
        password = providers.environmentVariable("JETBRAINS_PRIVATE_KEY_PASSWORD")
    }
}
