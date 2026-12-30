package at.quickme.overdub.gradle

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SetupCommandTest {
    private val app = TestApp()
    private val cli: String = System.getProperty("overdub.cli")

    @Test
    fun `inspect the real project then set up a build and record a release`() {
        app.useGradleOfThisBuild()
        app.write("gradle.properties", "org.gradle.jvmargs=-Xmx1g\norg.gradle.workers.max=2\n")
        val build = File(app.dir, "build.gradle.kts")
        val original =
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                kotlin("plugin.compose") version "2.5.0"
            }
            kotlin {
                jvm("desktop")
                sourceSets.commonMain.dependencies {
                    implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                }
            }
            """
                .trimIndent()
        build.writeText(original)
        app.write("src/commonMain/kotlin/Main.kt", "fun greeting() = \"Hello\"")
        assertContains(app.output(cli, "doctor"), "overdub init")
        assertContains(app.output(cli, "init", "--dry-run"), "at.quickme.overdub")
        assertEquals(original, build.readText())
        assertContains(app.output(cli, "init", "--release", "1.2"), "overdub release")
        val configured = build.readText()
        assertContains(configured, "id(\"at.quickme.overdub\") version \"${app.version}\"")
        assertContains(app.output(cli, "init"), "already")
        assertEquals(configured, build.readText())
        val report = app.output(cli, "doctor")
        for (detail in
            listOf(
                "2.5.0",
                "desktop",
                "1.2",
                "Compose runtime 1.13.0",
                app.version,
            )) assertContains(
            report,
            detail,
        )
        val output = app.output(cli, "release")
        assertTrue(File(app.dir, "overdub/1.2/desktop.manifest").isFile, output)
        app.delete()
    }
}
