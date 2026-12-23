package at.quickme.overdub.gradle

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.testkit.runner.GradleRunner
import org.opentest4j.AssertionFailedError

/** Uses the published plugin in a small app, the way an app project does. */
class OverdubPluginTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-app").toFile()
    private val repository = System.getProperty("overdub.repository")
    private val version = System.getProperty("overdub.version")

    @Test
    fun `store build, update and update with another library`() {
        write("settings.gradle.kts", SETTINGS)
        write(
            "gradle.properties",
            "org.gradle.jvmargs=-Xmx1g\norg.gradle.configuration-cache=true\n",
        )
        write("build.gradle.kts", build("1.10.2"))
        write("src/commonMain/kotlin/App.kt", app("\"count \" + count"))
        write("src/desktopMain/kotlin/Main.kt", MAIN)
        write(
            "src/desktopMain/kotlin/Optional.kt",
            "fun optionalLog() = org.slf4j.LoggerFactory.getILoggerFactory()",
        )

        val library =
            File(AssertionFailedError::class.java.protectionDomain.codeSource.location.toURI())
        library.copyTo(File(dir, "libs/plain.jar"))
        write(
            "src/desktopMain/kotlin/Plain.kt",
            "fun plainFile() = org.opentest4j.AssertionFailedError().isActualDefined",
        )

        run("compileKotlinDesktop", "classpath", "-Poverdub.mode=host")
        val release = File(dir, "overdub/1.0")
        assertTrue(File(release, "desktop.manifest").length() > 0)
        assertContains(
            File(release, "desktop.libraries").readText(),
            "kotlinx-coroutines-core-jvm:1.10.2",
        )
        val manifest = File(release, "desktop.manifest").readText()
        assertContains(manifest, "call:kotlinx.coroutines/async(")
        assertFalse(
            Regex("(?m)^N\\t.*(org\\.slf4j|optionalLog\\()").containsMatchIn(manifest),
            "the app is only compiled against this library, so updates must not call it",
        )
        assertContains(manifest, "call:org.opentest4j.AssertionFailedError.isActualDefined(")
        assertContains(manifest, "plainFile()")
        val installed = File(dir, "installed").also { File(dir, CLASSES).copyRecursively(it) }

        write("src/commonMain/kotlin/App.kt", app("\"now \" + (count + 1)"))
        run("compileKotlinDesktop", "-Poverdub.mode=patch")
        val patch = File(dir, "build/overdub/desktop/patch.bin")
        assertTrue(patch.exists())
        assertEquals("count 1", start(installed))
        assertEquals("now 2", start(installed, patch.path))

        write("build.gradle.kts", build("1.11.0"))
        val refused = runner("compileKotlinDesktop", "-Poverdub.mode=patch").buildAndFail().output
        assertContains(refused, "libraries changed since the store build")
        assertContains(refused, "kotlinx-coroutines-core-jvm: 1.10.2 -> 1.11.0")
        dir.deleteRecursively()
    }

    @Test
    fun `library changes are listed by name`() {
        assertEquals(
            listOf("a:x: 1 -> 2", "a:y:1 was removed", "a:z:3 is new"),
            libraryChanges(
                listOf("a:x:1", "a:y:1", "project :core"),
                listOf("a:x:2", "a:z:3", "project :core"),
            ),
        )
    }

    private fun write(path: String, text: String) =
        File(dir, path).also { it.parentFile.mkdirs() }.writeText(text)

    private fun runner(vararg arguments: String) =
        GradleRunner.create()
            .withProjectDir(dir)
            .withArguments(*arguments, "--stacktrace", "--console=plain")

    private fun run(vararg arguments: String) = runner(*arguments).build()

    private fun start(classes: File, vararg arguments: String): String {
        val classpath =
            classes.path + File.pathSeparator + File(dir, "build/classpath.txt").readText()
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process =
            ProcessBuilder(java, "-cp", classpath, "MainKt", *arguments)
                .redirectErrorStream(true)
                .start()
        return process.inputStream.bufferedReader().readText().trim()
    }

    private val SETTINGS =
        """
        pluginManagement { repositories { maven("$repository"); gradlePluginPortal(); mavenCentral(); google() } }
        dependencyResolutionManagement { repositories { maven("$repository"); mavenCentral(); google() } }
        rootProject.name = "app"
        """

    private fun build(coroutines: String) =
        """
        plugins {
            kotlin("multiplatform") version "2.5.0"
            kotlin("plugin.compose") version "2.5.0"
            id("at.quickme.overdub") version "$version"
        }
        overdub { release = "1.0" }
        kotlin {
            jvm("desktop")
            sourceSets.commonMain.dependencies {
                implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core") { version { strictly("$coroutines") } }
            }
            sourceSets.named("desktopMain") {
                dependencies {
                    compileOnly("org.slf4j:slf4j-api:2.0.17")
                    implementation(files("libs/plain.jar"))
                }
            }
        }
        tasks.register("classpath") {
            val file = layout.buildDirectory.file("classpath.txt")
            val files = files(configurations.named("desktopRuntimeClasspath"))
            inputs.files(files)
            outputs.file(file)
            doLast { file.get().asFile.writeText(files.asPath) }
        }
        """

    private fun app(text: String) =
        """
        import androidx.compose.runtime.Composable

        val count = 1
        fun text(): String = $text
        @Composable fun App(show: (String) -> Unit) { show(text()) }
        """

    private companion object {
        const val CLASSES = "build/classes/kotlin/desktop/main"
        const val MAIN =
            """
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import java.io.File

            fun main(arguments: Array<String>) {
                arguments.firstOrNull()?.let { Overdub.install(Overdub.parse(File(it).readBytes(), 0, OverdubApp)) }
                println(text())
            }
            """
    }
}
