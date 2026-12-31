package at.quickme.overdub.gradle

import java.io.File
import org.gradle.testkit.runner.GradleRunner

/** An app project in a folder of its own that uses the plugin the way it is published. */
internal class TestApp {
    val dir: File = kotlin.io.path.createTempDirectory("overdub-app").toFile()
    val version: String = System.getProperty("overdub.version")
    private val repository = System.getProperty("overdub.repository")

    init {
        write(
            "settings.gradle.kts",
            """
            pluginManagement { repositories { maven("$repository"); gradlePluginPortal(); mavenCentral(); google() } }
            dependencyResolutionManagement {
                repositories {
                    maven("$repository")
                    mavenCentral { content { excludeGroupAndSubgroups("androidx") } }
                    google()
                }
            }
            rootProject.name = "app"
            """,
        )
    }

    fun write(path: String, text: String) =
        File(dir, path).also { it.parentFile.mkdirs() }.writeText(text)

    fun append(path: String, text: String) = File(dir, path).appendText("\n" + text)

    fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(dir)
            .withArguments(*arguments, "--stacktrace", "--console=plain")

    fun run(vararg arguments: String) = runner(*arguments).build()

    /** For commands that start Gradle on their own. */
    fun useGradleOfThisBuild() {
        val wrapper = File("../../gradlew").canonicalPath
        write("gradlew", "#!/bin/sh\nexec '$wrapper' -p '$dir' \"$@\"\n")
        File(dir, "gradlew").setExecutable(true)
    }

    /** What a program prints. */
    fun output(program: String, vararg arguments: String): String =
        ProcessBuilder(File(dir, program).takeIf { it.exists() }?.path ?: program, *arguments)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
            .inputStream
            .bufferedReader()
            .readText()
            .trim()

    /** Makes both keys and returns the public one that signs updates. */
    fun keygen(cli: String, file: String = "overdub.key"): String =
        output(cli, "keygen", file).substringAfter("listOf(\"").substringBefore('"')

    /** Only at the end of a test that passed: otherwise the folder shows what went wrong. */
    fun delete() = dir.deleteRecursively()
}
