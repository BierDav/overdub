package at.quickme.overdub.cli

import com.github.ajalt.clikt.testing.test
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class SetupTest {
    private val root = kotlin.io.path.createTempDirectory("overdub-setup").toFile()
    private val build =
        File(root, "build.gradle.kts").apply {
            writeText("plugins { alias(libs.plugins.kmp) }\r\n")
        }

    @AfterTest
    fun clean() {
        root.deleteRecursively()
    }

    private fun run(command: String, vararg args: String) =
        overdub().test(listOf(command, "--project", root.path) + args)

    private fun project(
        vararg names: String,
        unsupported: String? = null,
        kotlin: String = "2.5.0",
    ) {
        File(root, "settings.gradle.kts").writeText("")
        File(root, "gradlew").apply {
            writeText(
                "#!/bin/sh\n" +
                    names.joinToString("\n") { name ->
                        val info =
                            obj(
                                "path" to name,
                                "build" to build.path,
                                "kotlin" to kotlin,
                                "targets" to "desktop",
                                "unsupported" to unsupported,
                            )
                        "echo 'overdub-project $info'"
                    }
            )
            setExecutable(true)
        }
    }

    @Test
    fun `init never guesses between modules or accepts Kotlin in a release`() {
        project(":app", ":lib")
        val original = build.readText()
        val ambiguous = run("init")
        assertEquals(1, ambiguous.statusCode, ambiguous.output)
        assertContains(ambiguous.output, "--module")
        val invalid = run("init", "--module", ":lib", "--release", "1\") }")
        assertContains(invalid.output, "release")
        assertEquals(original, build.readText())
        val preview = run("init", "--dry-run", "--module", ":app")
        assertEquals(0, preview.statusCode, preview.output)
        assertContains(preview.output, "alias(libs.plugins.kmp)")
        assertEquals(original, build.readText())
    }

    @Test
    fun `preview accepts both supported compilers and rejects an unknown patch version`() {
        for (version in listOf("2.4.21", "2.5.0")) {
            project(":app", kotlin = version)
            val result = run("init", "--dry-run")
            assertEquals(0, result.statusCode, result.output)
        }
        project(":app", kotlin = "2.4.20")
        val result = run("init", "--dry-run")
        assertEquals(1, result.statusCode, result.output)
        assertContains(result.output, "2.4.21")
    }

    @Test
    fun `init stops before changing a project with an unsupported target`() {
        project(":app", unsupported = "browser")
        val original = build.readText()
        val result = run("init")
        assertContains(result.output, "browser")
        assertEquals(1, result.statusCode)
        assertEquals(original, build.readText())
    }

    @Test
    fun `doctor reports missing plugin and init restores the build if validation fails`() {
        project(":app")
        val report = run("doctor")
        assertEquals(1, report.statusCode, report.output)
        assertContains(report.output, "overdub init")
        val original = build.readText()
        val result = run("init")
        assertEquals(1, result.statusCode, result.output)
        assertContains(result.output, "restored")
        assertEquals(original, build.readText())
    }
}
