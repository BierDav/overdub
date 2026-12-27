package at.quickme.overdub.gradle

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

@EnabledIfSystemProperty(named = "overdub.android", matches = "true")
class ApkPluginTest {
    @Test
    fun `only the debug variant gets an updater and installer permissions`() {
        val app = TestApp()
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.5.0" apply false
                id("com.android.application") version "9.5.3"
                id("at.quickme.overdub.apk") version "${app.version}"
            }
            android {
                namespace = "org.example.dev"
                compileSdk { version = release(37) { minorApiLevel = 1 } }
                defaultConfig { minSdk = 26 }
            }
            overdubApk {
                channel = "nightly"
                server = "https://example.org"
                publicKey = "B" + "A".repeat(86) + "="
            }
        """
                .trimIndent(),
        )
        app.write("src/main/AndroidManifest.xml", "<manifest><application /></manifest>")
        app.append("settings.gradle.kts", "include(\":shared\")")
        app.write(
            "shared/build.gradle.kts",
            """
            plugins { kotlin("multiplatform"); id("at.quickme.overdub") }
            kotlin { jvm() }
            overdub { release = "1" }
            """
                .trimIndent(),
        )
        app.run(
            "processDebugMainManifest",
            "processReleaseMainManifest",
            ":shared:generateOverdubSources",
        )
        assertFalse(
            app.dir.resolve(".gradle/overdub/dev.key").exists(),
            "APK updates must not enable previews",
        )
        fun manifest(variant: String) =
            app.dir
                .resolve("build/intermediates/merged_manifest/$variant")
                .walk()
                .single { it.name == "AndroidManifest.xml" }
                .readText()
        val debug = manifest("debug")
        val release = manifest("release")
        assertContains(debug, "value:nightly")
        assertContains(debug, "REQUEST_INSTALL_PACKAGES")
        assertFalse("INSTALL_PACKAGES" in release || "at.quickme.overdub" in release)
        assertFalse("shizuku" in debug.lowercase())
        app.append("build.gradle.kts", "overdubApk { shizuku = true }")
        app.run("processDebugMainManifest", "processReleaseMainManifest")
        val enabled = manifest("debug")
        assertContains(enabled, "value:SHIZUKU")
        assertContains(enabled, "org.example.dev.shizuku")
        assertContains(enabled, "moe.shizuku.manager.permission.API_V23")
        assertFalse("at.quickme.overdub.installer" in enabled)
        assertFalse("shizuku" in manifest("release").lowercase())
        app.delete()
    }
}
