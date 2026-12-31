package at.quickme.overdub.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
        screen("changed\" + missing + \"")

        Dev().use { dev ->
            val link = dev.waitFor("overdub://dev/")
            dev.waitFor("waiting for the app, to see which build it is")
            val shown = CompletableFuture.supplyAsync { start("1.0", link) }
            assertEquals("waiting for changes of desktop 1.0", dev.waitFor("waiting for changes"))
            assertEquals(
                "src/commonMain/kotlin/App.kt:3:79 Unresolved reference 'missing'.",
                errorsInApp(),
            )
            screen("changed")
            assertEquals("one, changed", shown.get(6, TimeUnit.MINUTES))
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

    /** The phone has Main, and the code is in a build of its own inside of the app. */
    @Test
    fun `a new checkout shows its code in Main without any file but those of the server`() {
        val part = File(dir, "part")
        build(coroutines = "1.10.2")
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        screen("one")
        app.run("overdubRelease", "classpath", "-Poverdub.release=1.0")
        File(dir, "build/classes/kotlin/desktop/main").copyRecursively(installed("1.0"))
        File(dir, "build/classpath.txt").copyTo(File(dir, "classpath.txt"))
        val files = mapOf("1.0" to zip("part/overdub/1.0", File(dir, "overdub/1.0")))
        for (name in listOf("build", ".gradle", "overdub")) File(dir, name).deleteRecursively()
        for (name in listOf("settings.gradle.kts", "build.gradle.kts", "src")) File(dir, name).run {
            copyRecursively(File(part, name))
            deleteRecursively()
        }
        app.write("settings.gradle.kts", "rootProject.name = \"all\"")
        app.useGradleOfThisBuild()
        // a real one starts the build in the folder where it is called
        File(dir, "gradlew").run { writeText(readText().replace("'$dir'", "\"\$PWD\"")) }
        app.output("git", "init", "--quiet")

        TrackServer(File(dir, "server"), files).use { server ->
            // what the plugin for Android does, see ApkPluginTest
            app.write(
                "build.gradle.kts",
                """
                val mode = providers.gradleProperty("overdub.share").get()
                val answer = file("build/overdub/share/app.txt")
                tasks.register("overdubShare") {
                    doLast { check(mode == "live"); answer.parentFile.mkdirs(); answer.writeText("${server.address}/shop") }
                }
                """,
            )
            screen("changed", "part/")
            Dev("--live", command = "share", server = server).use { dev ->
                val link = dev.waitFor("overdub://dev/")
                assertContains(dev.waitFor("https://"), "${server.address}/shop/dev#")
                assertContains(dev.waitFor("waiting for changes"), "desktop 1.0")
                assertEquals("one, changed", start("1.0", link))
            }
        }
        assertEquals("*\n", File(part, "overdub/1.0/.gitignore").readText())
        app.delete()
    }

    private fun zip(path: String, folder: File): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (file in folder.listFiles().orEmpty()) {
                zip.putNextEntry(ZipEntry("$path/${file.name}"))
                zip.write(file.readBytes())
            }
        }
        return bytes.toByteArray()
    }

    private inner class Dev(
        vararg arguments: String,
        command: String = "dev",
        server: TrackServer? = null,
    ) : AutoCloseable {
        private val said = LinkedBlockingQueue<String>()
        private val process =
            ProcessBuilder(System.getProperty("overdub.cli"), command, *arguments)
                .directory(dir)
                .redirectErrorStream(true)
                // Phones that happen to be connected have nothing to do with this.
                .apply {
                    environment()["ANDROID_SERIAL"] = "none"
                    environment()["OVERDUB_TOKEN"] = "secret"
                    if (server != null) environment()["OVERDUB_OPTS"] = server.trust
                }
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

    private fun errorsInApp(): String {
        val file = File(dir, "errors.txt")
        repeat(1200) {
            if (file.exists() && file.length() > 0) return file.readText()
            Thread.sleep(100)
        }
        error("the app got no errors")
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

    private fun screen(text: String, folder: String = "") =
        app.write(
            "${folder}src/commonMain/kotlin/App.kt",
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
            import at.quickme.overdub.dev.*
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
                    OverdubDevSession(
                        OverdubApp,
                        args[0],
                        onActivity = {
                            if (it.phase == DevPhase.BUILD_FAILED)
                                java.io.File("errors.txt").writeText(it.reason.orEmpty())
                        },
                    ) {
                        Screen { texts += it }
                    }
                }
                for (frame in 1L..30_000L) {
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
