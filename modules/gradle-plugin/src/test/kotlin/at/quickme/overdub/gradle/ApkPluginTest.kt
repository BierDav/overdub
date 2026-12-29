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

    @Test
    fun `a release build gets tracks only with a key for them, and never goes to a store`() {
        val app = TestApp()
        val main = "B" + "A".repeat(86) + "="
        val tracks = "BB" + "A".repeat(85) + "="
        fun build(options: String) =
            app.write(
                "build.gradle.kts",
                """
                plugins {
                    id("com.android.application") version "9.5.3"
                    id("at.quickme.overdub.apk") version "${app.version}"
                }
                android {
                    namespace = "org.example.shop"
                    compileSdk { version = release(37) { minorApiLevel = 1 } }
                    defaultConfig { minSdk = 26 }
                }
                overdubApk {
                    buildTypes = setOf("release")
                    server = "https://example.org/shop"
                    publicKey = "$main"
                    $options
                }
                """
                    .trimIndent(),
            )
        app.write("src/main/AndroidManifest.xml", "<manifest><application /></manifest>")
        app.write("db/1.sqm", "CREATE TABLE a (b TEXT);")
        app.write("db/2.sqm", "CREATE TABLE c (d TEXT);")
        fun refused(options: String, why: String, task: String = "processReleaseMainManifest") {
            build(options)
            assertContains(app.runner(task).buildAndFail().output, why)
        }
        refused("", "needs a trackKey")
        refused("trackKey = \"$main\"", "another one than publicKey")
        refused("trackKey = \"$tracks\"; shizuku = true", "Shizuku")
        val right =
            "trackKey = \"$tracks\"; migrations.from(fileTree(\"db\")); dataVersions.put(\"sdk\", 26L)"
        refused(right, "Leave it out of overdubApk for Google Play", ":bundleRelease")

        app.run("processReleaseMainManifest", "processDebugMainManifest")
        fun manifest(variant: String) =
            app.dir
                .resolve("build/intermediates/merged_manifest/$variant")
                .walk()
                .single { it.name == "AndroidManifest.xml" }
                .readText()
        val release = manifest("release")
        assertContains(release, "value:$tracks")
        assertContains(release, Regex("value:[0-9a-f]{16},[0-9a-f]{16},sdk=26\""))
        assertContains(release, "android:pathPrefix=\"/shop/track/\"")
        assertContains(release, "android:host=\"org.example.shop\"")
        assertFalse("at.quickme.overdub" in manifest("debug"))
        app.delete()
    }
}
