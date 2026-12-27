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
        app.run("processDebugMainManifest", "processReleaseMainManifest")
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
        app.delete()
    }
}
