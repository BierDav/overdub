package at.quickme.overdub.gradle

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * `overdub dev` in a checkout that has built nothing, while an app from somewhere else runs: only
 * the files that `overdubRelease` kept are there.
 */
class DevReleaseTest {
    private val app = TestApp()
    private val dir = app.dir

    @Test
    fun `the running release decides what the changes are compared with`() {
        build(coroutines = "1.10.2")
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        for ((release, text) in listOf("1.0" to "one", "1.1" to "two")) {
            screen(text)
            app.run("overdubRelease", "classpath", "-Poverdub.release=$release")
            File(dir, "build/classes/kotlin/desktop/main").copyRecursively(installed(release))
        }
        File(dir, "build/classpath.txt").copyTo(File(dir, "classpath.txt"))
        for (name in listOf("build", ".gradle")) File(dir, name).deleteRecursively()
        app.useGradleOfThisBuild()
        screen("changed")

        Dev().use { dev ->
            val link = dev.waitFor("overdub://dev/")
            dev.waitFor("waiting for the app, to see which build it is")
            val shown = CompletableFuture.supplyAsync { start("1.0", link) }
            assertEquals("waiting for changes of desktop 1.0", dev.waitFor("waiting for changes"))
            assertEquals("one, changed", shown.get(3, TimeUnit.MINUTES))
        }
        assertFalse(File(dir, "build/overdub/installed").exists(), "the app is not built again")

        // no update can bring another library, and nobody should have to guess that
        build(coroutines = "1.11.0")
        Dev("--release", "1.1").use { dev ->
            dev.waitFor("waiting for changes of desktop 1.1")
            dev.waitFor("libraries changed since the store build")
            assertContains(dev.waitFor("coroutines-core-jvm"), "1.10.2 -> 1.11.0")
        }

        // Gradle compiles for one app at a time, so the target alone is not enough
        File(dir, "overdub/1.1").copyRecursively(File(dir, "other/overdub/1.1"))
        Dev("--release", "1.1", "--target", "desktop").use { dev ->
            assertContains(dev.waitFor("waiting for"), "to see which build it is")
        }
        assertContains(
            app.output(System.getProperty("overdub.cli"), "dev", "--release", "2.0"),
            "there is no release 2.0, only 1.0, 1.1",
        )
        app.delete()
    }

    private inner class Dev(vararg arguments: String) : AutoCloseable {
        private val said = LinkedBlockingQueue<String>()
        private val process =
            ProcessBuilder(System.getProperty("overdub.cli"), "dev", *arguments)
                .directory(dir)
                .redirectErrorStream(true)
                // Phones that happen to be connected have nothing to do with this.
                .apply { environment()["ANDROID_SERIAL"] = "none" }
                .start()

        init {
            val lines = process.inputStream.bufferedReader()
            Thread { lines.forEachLine(said::add) }.apply { isDaemon = true }.start()
        }

        fun waitFor(text: String): String {
            val before = ArrayList<String>()
            while (before.lastOrNull()?.contains(text) != true) before +=
                checkNotNull(said.poll(3, TimeUnit.MINUTES)) { "no '$text' in $before" }
            return before.last()
        }

        override fun close() {
            process.destroy()
            process.waitFor()
        }
    }

    private fun installed(release: String) = File(dir, "installed/$release")

    private fun start(release: String, link: String) =
        app.output(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Djava.awt.headless=true",
            "-cp",
            installed(release).path + File.pathSeparator + File(dir, "classpath.txt").readText(),
            "MainKt",
            link,
        )

    private fun screen(text: String) =
        app.write(
            "src/commonMain/kotlin/App.kt",
            """
            import androidx.compose.runtime.Composable
            @Composable fun Screen(show: (String) -> Unit) { show("$text") }
            """,
        )

    private fun build(coroutines: String) =
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                kotlin("plugin.compose") version "2.5.0"
                id("at.quickme.overdub") version "${app.version}"
            }
            overdub { release = "1.0" }
            kotlin {
                jvm("desktop")
                sourceSets.commonMain.dependencies {
                    implementation("at.quickme.overdub:overdub-dev:${app.version}")
                    implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core") { version { strictly("$coroutines") } }
                }
            }
            tasks.register("classpath") {
                val file = layout.buildDirectory.file("classpath.txt")
                val files = files(configurations.named("desktopRuntimeClasspath"))
                inputs.files(files)
                outputs.file(file)
                doLast { file.get().asFile.writeText(files.asPath) }
            }
            """,
        )

    private companion object {
        /** Shows the app without a window, until its text has changed. */
        const val MAIN =
            """
            import androidx.compose.runtime.*
            import at.quickme.overdub.app.OverdubApp
            import at.quickme.overdub.dev.OverdubDev
            import kotlinx.coroutines.*

            private object Nothing : AbstractApplier<Unit>(Unit) {
                override fun insertTopDown(index: Int, instance: Unit) {}
                override fun insertBottomUp(index: Int, instance: Unit) {}
                override fun remove(index: Int, count: Int) {}
                override fun move(from: Int, to: Int, count: Int) {}
                override fun onClear() {}
            }

            fun main(args: Array<String>) = runBlocking {
                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(coroutineContext + clock)
                launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
                val texts = LinkedHashSet<String>()
                Composition(Nothing, recomposer).setContent {
                    OverdubDev(OverdubApp, args[0]) { Screen { texts += it } }
                }
                for (frame in 1L..15_000L) {
                    delay(10)
                    clock.sendFrame(frame * 16_000_000)
                    if (texts.size == 2) break
                }
                println(texts.joinToString())
                System.exit(0)
            }
            """
    }
}
