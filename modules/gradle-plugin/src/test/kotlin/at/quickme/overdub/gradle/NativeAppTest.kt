package at.quickme.overdub.gradle

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

/**
 * The same round as on the JVM, but as machine code. Everything else in this repository runs the
 * interpreter for the JVM, and iOS uses the same one as macOS.
 */
@EnabledOnOs(OS.MAC)
class NativeAppTest {
    private val app = TestApp()

    @Test
    @Tag("apple-kotlin24")
    fun `earlier Kotlin links the published Native libraries and installs an update`() {
        checkUpdate("2.4.21")
        app.delete()
    }

    @Test
    @Tag("apple-apps")
    fun `an executable takes an update, at its start and while it runs`() {
        checkUpdate("2.5.0")
        app.write("src/macosMain/kotlin/Button.kt", button(BUTTON))

        app.write("src/commonMain/kotlin/Order.kt", order(new = false))
        app.write("src/commonMain/kotlin/App.kt", app(""))
        app.useGradleOfThisBuild()
        assertEquals(
            "taps aa 0, taps aa 1, clicks bb 1, clicks bb 2",
            reload(
                crash = {
                    val broken = "error(\"what somebody typed\")"
                    app.write("src/commonMain/kotlin/App.kt", app("", word = broken))
                },
                change = { app.write("src/commonMain/kotlin/App.kt", app(CHANGES)) },
            ),
        )

        val executable = File(app.dir, "build/bin/macosArm64/debugExecutable/app.kexe").path
        Rollback(app, "macosArm64", listOf(executable)) {
                app.write("src/commonMain/kotlin/App.kt", app("", it))
            }
            .check("Ada has 2, sum 3, [1]")
        app.delete()
    }

    private fun checkUpdate(kotlin: String) {
        app.write("gradle.properties", "org.gradle.jvmargs=-Xmx3g\n")
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "$kotlin"
                kotlin("plugin.compose") version "$kotlin"
                id("at.quickme.overdub") version "${app.version}"
            }
            overdub {
                release = "1.0"
                api.add("platform.Speech/SFSpeechRecognizer")
                api.add("platform.AVFoundation/requestAccessForMediaType")
            }
            kotlin {
                macosArm64 { binaries.executable { entryPoint = "main" } }
                sourceSets.commonMain.dependencies {
                    implementation("at.quickme.overdub:overdub-dev:${app.version}")
                    implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                }
            }
            """,
        )
        app.write("src/macosMain/kotlin/Main.kt", MAIN)
        app.write("src/macosMain/kotlin/Screen.kt", SCREEN)
        app.write("src/macosMain/kotlin/Button.kt", button(BUTTON))
        app.write("src/commonMain/kotlin/Order.kt", order(new = false))
        app.write("src/commonMain/kotlin/App.kt", app(""))
        app.run("linkDebugExecutableMacosArm64", "overdubRelease")
        assertEquals("Ada has 2, sum 3, [1], old", start())
        // Overdub offers what the app uses of a delegate, but must not link the classes in its
        // other functions: one of a newer system would keep the app from starting on an older one.
        val linked =
            app.output("/usr/bin/nm", "-u", "build/bin/macosArm64/debugExecutable/app.kexe")
        assertContains(linked, "_OBJC_CLASS_\$_NSObject")
        assertFalse("_OBJC_CLASS_\$_NSUserActivity" in linked, "a class that the app never uses")
        // Apple refuses an app that has this name in it, but no reason for the user in its plist.
        val names =
            app.output("/usr/bin/strings", "-a", "build/bin/macosArm64/debugExecutable/app.kexe")
        assertContains(names, "distanceFilter")
        assertFalse("requestWhenInUseAuthorization" in names, "a question that the app never asks")
        assertContains(names, "\nrequestAuthorization:\n")
        assertContains(names, "\nrequestAccessForMediaType:completionHandler:\n")

        app.write("src/commonMain/kotlin/Order.kt", order(new = true))
        app.write("src/commonMain/kotlin/App.kt", app(CHANGES))
        app.write("src/macosMain/kotlin/Button.kt", button(NEW_BUTTON))
        app.run("overdubUpdateMacosArm64", "-Poverdub.mode=patch")
        assertEquals(
            "Ada owns 2 (Text), sum 6, [1, 2], late 7, <3>, 3[3]5, new false",
            start("build/overdub/patch/macosArm64/update.ovd"),
        )
    }

    private fun start(vararg arguments: String) =
        app.output("build/bin/macosArm64/debugExecutable/app.kexe", *arguments)

    /** The app is running with the old code when [crash] happens, and goes back to it. */
    private fun reload(crash: () -> Unit, change: () -> Unit): String {
        val command = System.getProperty("overdub.cli")
        val said = LinkedBlockingQueue<String>()
        val builder = ProcessBuilder(command, "dev").directory(app.dir).redirectErrorStream(true)
        // Phones that happen to be connected have nothing to do with this.
        builder.environment()["ANDROID_SERIAL"] = "none"
        val dev = builder.start()
        thread(isDaemon = true) { dev.inputStream.bufferedReader().forEachLine(said::add) }
        fun waitFor(text: String): List<String> {
            val before = ArrayList<String>()
            while (before.lastOrNull()?.contains(text) != true) before +=
                checkNotNull(said.poll(2, TimeUnit.MINUTES)) { "no '$text' in $before" }
            return before
        }
        try {
            waitFor("like the installed app")
            val screen = CompletableFuture.supplyAsync { start("watch") }
            waitFor("an app is connected")
            Thread.sleep(QUIET)
            crash()
            val news = waitFor("crashed, an earlier version is back:") + waitFor("    in /word")
            assertFalse(news.any { "on the screen" in it || "typed" in it }, "$news")
            change()
            // before that, it has said why it crashed
            return screen.get(3, TimeUnit.MINUTES).lines().last()
        } finally {
            dev.destroy()
            dev.waitFor()
        }
    }

    /**
     * A constructor that gives all its start values the same arguments. In a file of its own
     * because hot reload starts the screen again if a class changes.
     */
    private fun order(new: Boolean) =
        """
        value class Id(val number: Int)
        class Order(
            val id: Id, count: Long, vararg extras: Int,
            val a: Int = 1, val b: Int = 2, val c: Int = 3, val d: Int = 4, val e: Int = 5,
        ) {
            val total = count ${if (new) "+ id.number" else ""}
            val all: Any = listOf(total)
            init { total.toString() }
            val sum = a + b
            val rest = c + d + e
            val last = extras.size ${if (new) "+ count" else ""}
        }
        """

    private fun app(
        changes: String,
        body: String = "return text()",
        word: String = if (changes.isEmpty()) "\"a\"" else "\"b\"",
    ): String {
        val new = changes.isNotEmpty()
        return """
            import androidx.compose.runtime.*
            import kotlinx.coroutines.delay
            import kotlinx.coroutines.runBlocking

            interface Named { val name: String }
            data class Person(override val name: String, val things: List<Int>) : Named

            fun describe(it: Named, count: Int) =
                ${if (new) "\"\${it.name} owns \$count (\${label(it.name)})\"" else "\"\${it.name} has \$count\""}

            fun sum(numbers: List<Int>) = numbers.fold(0) { all, one -> all + one ${if (new) "* 2" else ""} }

            suspend fun load(): List<Int> {
                delay(1)
                return ${if (new) "listOf(1).also { delay(1) } + 2" else "listOf(1)"}
            }

            fun text(): String {
                val ada = Person("Ada", listOf(1, 2))
                return describe(ada, ada.things.size) + ", sum " + sum(ada.things) + ", " +
                    runBlocking { load() } ${if (new) "+ extra()" else ""}
            }

            fun changing(): String { $body }

            fun word(): String = $word

            // Like a drawing: only another lambda makes it again. Native code has one for all calls.
            @Composable fun drawn(draw: () -> String) = remember(draw) { draw() }

            // An edit of word() has to show here, although nothing in this function changes.
            @Composable fun words() = remember { word() } + drawn { word() }

            @Composable fun App(show: @Composable (String, () -> Unit) -> Unit) {
                var taps by remember { mutableStateOf(0) }
                show("${if (new) "clicks" else "taps"} " + words() + " " + taps) { taps++ }
            }
            $changes
            """
    }

    private fun button(body: String) =
        """
            import kotlinx.cinterop.ExperimentalForeignApi
            import platform.AppKit.NSButton
            import platform.Foundation.NSMakeRect

            @OptIn(ExperimentalForeignApi::class)
            fun button(): String = $body
            """

    private companion object {
        const val QUIET = 1500L

        /** New classes, a new lambda and an error that crosses from native code. */
        const val CHANGES =
            """
            fun label(x: Any) = when (x) { is String -> "Text"; else -> "?" }
            class Boxed<T>(val value: T) { override fun toString() = "<" + value + ">" }
            fun extra(): String {
                val late = try { emptyList<Int>().iterator().next() } catch (e: NoSuchElementException) { 7 }
                val order = Order(Id(1), 2, 7, 7, 7)
                return ", late " + late + ", " + Boxed(3) + ", " + order.total + order.all + order.last
            }
            """

        const val MAIN =
            """
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import kotlinx.cinterop.*
            import platform.AppKit.NSApplicationDelegateProtocol
            import platform.AppKit.NSView
            import platform.CoreLocation.CLLocationManager
            import platform.Foundation.NSMakeRect
            import platform.Foundation.NSSelectorFromString
            import platform.darwin.NSObject
            import platform.posix.*

            @OptIn(ExperimentalForeignApi::class)
            fun read(path: String): ByteArray {
                val file = checkNotNull(fopen(path, "rb"))
                fseek(file, 0, SEEK_END)
                val bytes = ByteArray(ftell(file).toInt())
                rewind(file)
                bytes.usePinned { fread(it.addressOf(0), 1u, bytes.size.toULong(), file) }
                fclose(file)
                return bytes
            }

            ${Rollback.MAIN}

            class Delegate : NSObject(), NSApplicationDelegateProtocol

            // NSView() without a frame is not for subclasses, so Overdub must not offer it here
            @OptIn(ExperimentalForeignApi::class)
            class Dot : NSView(NSMakeRect(0.0, 0.0, 1.0, 1.0))

            @OptIn(ExperimentalForeignApi::class, at.quickme.overdub.OverdubInternalApi::class)
            fun main(arguments: Array<String>) {
                check(Delegate().respondsToSelector(NSSelectorFromString("init")))
                check(Dot().subviews.isEmpty())
                if (arguments.size == 2) return withUpdates(arguments[0], arguments[1], ::changing)
                val argument = arguments.firstOrNull()
                if (argument == "place") return println(CLLocationManager().distanceFilter)
                if (argument == "watch") return println(watch())
                argument?.let { Overdub.install(Overdub.parse(read(it), OverdubApp)) }
                println(text() + ", " + button())
            }
            """

        const val BUTTON =
            """NSButton(NSMakeRect(0.0, 0.0, 1.0, 1.0)).run { title = "old"; title }"""

        /** A function of the class itself, and one of its super class. The app uses neither. */
        const val NEW_BUTTON =
            """NSButton.checkboxWithTitle("new", null, null).run { enabled = false; title + " " + enabled }"""

        /** Shows the app without a window, and taps after every second change of its text. */
        const val SCREEN =
            """
            import androidx.compose.runtime.*
            import androidx.compose.runtime.snapshots.Snapshot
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

            fun watch(): String = runBlocking {
                val clock = BroadcastFrameClock()
                val recomposer = Recomposer(coroutineContext + clock)
                launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
                val texts = ArrayList<String>()
                var tap = {}
                Composition(Nothing, recomposer).setContent {
                    OverdubDev(OverdubApp) {
                        App { text, onTap ->
                            SideEffect { if (texts.lastOrNull() != text) texts += text }
                            tap = onTap
                        }
                    }
                }
                var tapped = 0
                for (frame in 1L..18_000L) {
                    if (texts.size % 2 == 1 && texts.size > tapped) {
                        tapped = texts.size
                        tap()
                    }
                    Snapshot.sendApplyNotifications()
                    delay(10)
                    clock.sendFrame(frame * 16_000_000)
                    if (texts.size == 4) break
                }
                coroutineContext.cancelChildren()
                texts.joinToString()
            }
            """
    }
}
