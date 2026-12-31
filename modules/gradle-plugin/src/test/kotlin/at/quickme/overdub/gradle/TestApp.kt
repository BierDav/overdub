package at.quickme.overdub.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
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

    /**
     * Adds a repository with another version of Overdub, whose compiler plugin computes every hash
     * in another way.
     *
     * @return the version
     */
    fun addOtherVersion(): String {
        val folder = File(repository.removePrefix("file:"), "at/quickme/overdub")
        for (name in listOf("overdub-compiler", "overdub-runtime", "overdub-runtime-jvm")) {
            val files = File(folder, "$name/$version").listFiles().orEmpty()
            // a snapshot has the time in the names of its files
            val pom = files.filter { it.extension == "pom" }.maxBy { it.name }
            val built = pom.name.removePrefix("$name-").removeSuffix(".pom")
            for (type in listOf("pom", "module", "jar")) {
                val content = File(pom.parentFile, "$name-$built.$type").readBytes()
                val to = File(dir, "other/at/quickme/overdub/$name/$OTHER/$name-$OTHER.$type")
                to.parentFile.mkdirs()
                if (type == "jar")
                    to.writeBytes(if (name.endsWith("compiler")) otherHashes(content) else content)
                else
                    to.writeText(
                        content.decodeToString().replace(built, OTHER).replace(version, OTHER)
                    )
            }
        }
        val settings = File(dir, "settings.gradle.kts")
        val text = settings.readText()
        check(REPOSITORIES in text)
        settings.writeText(
            text.replace(REPOSITORIES, "$REPOSITORIES maven(rootDir.resolve(\"other\"));")
        )
        return OTHER
    }

    /** The same change as `Compiler.OTHER_PLUGIN` in the tests of the compiler plugin. */
    private fun otherHashes(jar: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            val entries = ZipInputStream(jar.inputStream())
            for (entry in generateSequence { entries.nextEntry }) {
                zip.putNextEntry(ZipEntry(entry.name))
                val content = entries.readBytes().toString(Charsets.ISO_8859_1)
                val isHash = entry.name.endsWith("/codegen/ModelKt.class")
                val new = if (isHash) content.replace("SHA-256", "SHA-224") else content
                check(!isHash || new != content) { "the hash function is somewhere else now" }
                zip.write(new.toByteArray(Charsets.ISO_8859_1))
            }
        }
        return out.toByteArray()
    }

    fun write(path: String, text: String) =
        File(dir, path).also { it.parentFile.mkdirs() }.writeText(text)

    fun append(path: String, text: String) = File(dir, path).appendText("\n" + text)

    // These tests change a file and build at once. On a busy Mac, Gradle did not always hear of it.
    fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(dir)
            .withArguments(*arguments, "--stacktrace", "--console=plain", "--no-watch-fs")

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

    private companion object {
        const val OTHER = "0.0.1-other"
        const val REPOSITORIES = "dependencyResolutionManagement {\n                repositories {"
    }
}
