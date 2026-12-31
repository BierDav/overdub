package at.quickme.overdub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import at.quickme.overdub.OverdubHost
import com.sun.jna.Pointer
import dev.nucleusframework.application.*
import dev.nucleusframework.window.tao.TaoApplication
import dev.nucleusframework.window.tao.TaoMonitors
import dev.nucleusframework.window.tao.TaoWindow
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.junit.jupiter.api.condition.DisabledIf
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

@EnabledOnOs(OS.MAC)
class OwnWindowTest : NucleusApp() {
    @Test
    fun `the bubble is in a window of its own beside the app`() = run {
        beside("at the start") { it.left == app.left - 52.dp && it.top == app.top }
        assertEquals(
            SIZE,
            DpSize(content.width.dp, content.height.dp) / density,
            "the app is whole",
        )
        assertFalse(bubble().flag("canBecomeKeyWindow"), "it can take the keyboard")
        assertEquals(nsWindow(), bubble().pointer("parentWindow"), "it does not belong to the app")
        assertEquals(0, bubble().long("level"), "it is above other apps")

        second = true
        eventually("the second window") { QuietMac.windows("Second").size == 1 }
        delay(300)
        assertEquals(1, QuietMac.windows("Overdub").size, "one bubble for two windows")
        // Compose starts Java's event queue for any second window. The toolkit must not run.
        assertFalse(Thread.getAllStackTraces().keys.any { it.name == "AWT-AppKit" })
    }
}

/** The only one that needs nothing of AppKit. On Linux it needs a display with a window manager. */
@DisabledIf("at.quickme.overdub.ui.FollowTest#hasNoDisplay")
class FollowTest : NucleusApp() {
    @Test
    fun `it follows the window and goes where there is room`() = run {
        val screen = screen()
        beside("at the start") { it.left == app.left - 52.dp && it.width == 44.dp }

        state.position = WindowPosition(640.dp, 260.dp)
        beside("after a move") { app.left == 640.dp && it.left == 588.dp && it.top == 260.dp }

        state.position = WindowPosition(screen.left, 260.dp)
        beside("without room on the left") { it.left == app.right + 8.dp }

        state.size = DpSize(screen.width, SIZE.height)
        beside("without room on both sides") {
            app.width > screen.width - 60.dp &&
                it.left == app.left + 8.dp &&
                it.top == app.top + 48.dp
        }
        // Windows gives it to every window that appears, if the app has it.
        assertFalse(
            tao().any { it !== app!!.unsafe.taoWindow && it.isFocused },
            "the bubble has the keyboard",
        )
    }

    private companion object {
        @JvmStatic fun hasNoDisplay() = OS.current() == OS.LINUX && System.getenv("DISPLAY") == null
    }
}

@DisabledIf("at.quickme.overdub.ui.FollowTest#hasNoDisplay")
class QuitTest : NucleusApp() {
    @Test
    fun `the app can quit`() = run {
        beside("at the start") { it.left == app.left - 52.dp }
        // what the menu, the Dock and the end of a session do
        val quit =
            TaoApplication::class.java.methods.single {
                it.name.startsWith("requestQuit") && it.parameterCount == 2
            }
        quits = true
        quit.invoke(TaoApplication, tao(), false)
        delay(3000)
        fail("the app still runs")
    }
}

@EnabledOnOs(OS.MAC)
class MinimizedTest : NucleusApp() {
    @Test
    fun `it is gone while the window is minimised`() = run {
        beside("at the start") { it.left == app.left - 52.dp }
        repeat(2) {
            app!!.setMinimized(true)
            eventually("the bubble is gone") { !bubble().flag("isVisible") }
            app!!.setMinimized(false)
            beside("after it came back") { it.left == app.left - 52.dp }
            eventually("it belongs to the app") { bubble().pointer("parentWindow") == nsWindow() }
        }
    }
}

/** Not on a Mac that somebody works on. It would take the whole screen. */
@EnabledOnOs(OS.MAC)
@EnabledIfEnvironmentVariable(named = "CI", matches = ".+")
class FullScreenTest : NucleusApp() {
    @Test
    fun `it is gone in full screen`() = run {
        beside("at the start") { it.left == app.left - 52.dp }
        app!!.setFullscreen(true)
        eventually("the bubble is gone") { app!!.isFullscreen && !bubble().flag("isVisible") }
        delay(1500)
        app!!.setFullscreen(false)
        beside("after full screen") {
            !this@FullScreenTest.app!!.isFullscreen && it.left == app.left - 52.dp
        }
    }
}

@EnabledOnOs(OS.MAC)
class KeyboardTest : NucleusApp() {
    @Test
    fun `only open controls take the keyboard, and Escape gives it back`() = run {
        beside("at the start") { it.left == app.left - 52.dp }
        app!!.requestFocus()
        eventually("the app has the keyboard") { QuietMac.key == nsWindow() }
        picture("icon")

        QuietMac.move(bubble(), 22.0, 22.0)
        beside("under the pointer") { it.width == 212.dp && it.right == app.left - 8.dp }
        delay(500)
        picture("status")
        assertEquals(nsWindow(), QuietMac.key, "the pointer took the keyboard")

        QuietMac.click(bubble(), 190.0, 22.0)
        beside("after a click") {
            it.width == 344.dp &&
                it.height > 200.dp &&
                it.right == app.left - 8.dp &&
                it.top == app.top
        }
        eventually("the controls have the keyboard") { QuietMac.key == bubble() }
        // None if macOS does not let this process look at the screen.
        if (picture("controls") != null) {
            shows("light controls", "controls") { it > 180 }
            dark = true
            shows("dark controls", "controls-dark") { it < 80 }
        }

        // At the lower edge the controls stay, but macOS moves them along with the app.
        for (room in listOf(200.dp, 160.dp)) {
            var bottom = screen().bottom
            val y = bottom - room
            state.position = WindowPosition(700.dp, y)
            beside("at the lower edge") {
                // A window that another test minimises changes the Dock, also only for a moment.
                // The controls follow the app, not the Dock.
                bottom = maxOf(bottom, screen().bottom)
                app.top == y && it.bottom <= bottom && it.bottom > y
            }
        }

        QuietMac.escape(bubble())
        eventually("the app has the keyboard back") { QuietMac.key == nsWindow() }
        beside("after Escape") { it.height == 44.dp && it.right == app.left - 8.dp }
        assertFalse(bubble().flag("canBecomeKeyWindow"))
    }
}

/**
 * An app with a real window, behind all others and without the keyboard. See [QuietMac]. Tao can
 * run only once in a process, so each class has one test.
 */
abstract class NucleusApp {
    protected val state = WindowState(position = WindowPosition(700.dp, 200.dp), size = SIZE)
    protected var app by mutableStateOf<NucleusWindow?>(null)
    protected var content = IntSize.Zero
    protected var second by mutableStateOf(false)
    protected var dark by mutableStateOf(false)
    protected var quits = false

    protected val density
        get() = app!!.unsafe.taoWindow!!.scaleFactor

    protected fun bubble() = QuietMac.windows("Overdub").single()

    protected fun nsWindow() = Pointer(app!!.unsafe.taoWindow!!.nsWindowHandle!!)

    protected class Frames(val app: DpRect)

    protected fun screen() = TaoMonitors.forWindow(app!!.unsafe.taoWindow).workAreaDp()

    /** Tao has no public list of its windows. */
    protected fun tao(): Collection<TaoWindow> {
        val windows = TaoApplication::class.java.getDeclaredField("windows")
        windows.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return (windows.get(TaoApplication) as Map<Long, TaoWindow>).values
    }

    private fun frame(window: TaoWindow): DpRect? {
        val (x, y, width, height) = window.outerBoundsPx() ?: return null
        fun Long.toDp() = (this / window.scaleFactor).roundToInt().dp
        return DpRect(DpOffset(x.toDp(), y.toDp()), DpSize(width.toDp(), height.toDp()))
    }

    protected suspend fun beside(moment: String, right: Frames.(DpRect) -> Boolean) {
        var last: Any? = null
        eventually("beside the app $moment", { last }) {
            val window =
                tao().singleOrNull { it !== app!!.unsafe.taoWindow } ?: return@eventually false
            val frames = Frames(frame(app!!.unsafe.taoWindow!!) ?: return@eventually false)
            val bubble = frame(window) ?: return@eventually false
            last = "app ${frames.app}, bubble $bubble"
            (OS.current() != OS.MAC || bubble().flag("isVisible")) && frames.right(bubble)
        }
    }

    protected suspend fun eventually(
        what: String,
        seen: () -> Any? = { "" },
        condition: () -> Boolean,
    ) {
        // It has to stay so. A window can pass the right place on its way.
        var held = 0
        repeat(250) {
            held = if (condition()) held + 1 else 0
            if (held == 10) return
            delay(20)
        }
        fail("$what: ${seen()}")
    }

    /** With `OVERDUB_BUBBLE_EVIDENCE` set to a folder, the pictures stay there. */
    protected fun picture(name: String) =
        QuietMac.picture(bubble())?.also {
            val folder = System.getenv("OVERDUB_BUBBLE_EVIDENCE") ?: return@also
            ImageIO.write(it, "png", File(folder, "$name.png"))
        }

    /** A slow Mac needs a while to draw them. Until then the picture is black. */
    protected suspend fun shows(what: String, name: String, isRight: (Int) -> Boolean) {
        var last: Int? = null
        eventually(what, { "brightness $last" }) {
            last = picture(name)?.let(::brightness)
            last?.let(isRight) == true
        }
    }

    private fun brightness(picture: java.awt.image.BufferedImage) =
        picture.getRGB(picture.width / 2, picture.height - 12) and 0xff

    protected fun run(steps: suspend () -> Unit) {
        if (OS.current() == OS.MAC) QuietMac.install()
        var failure: Throwable? = IllegalStateException("Tao runs only once in a process")
        nucleusApplication(enableSingleInstance = false, exitProcessOnExit = false) {
            DecoratedWindow(onCloseRequest = ::exitApplication, state = state, title = "App") {
                SideEffect { app = nucleusWindow }
                OverdubDevFrame(Host, darkTheme = dark) {
                    Box(Modifier.fillMaxSize().background(Color.Red).onSizeChanged { content = it })
                    if (second)
                        DecoratedWindow(onCloseRequest = {}, title = "Second", focusable = false) {}
                }
            }
            LaunchedEffect(Unit) {
                try {
                    eventually("the app") { app?.boundsOnScreen() != null }
                    steps()
                    failure = null
                } catch (e: CancellationException) {
                    if (quits) failure = null
                    throw e
                } catch (e: Throwable) {
                    failure = e
                }
                exitApplication()
            }
        }
        failure?.let { throw it }
    }

    protected companion object {
        val SIZE = DpSize(640.dp, 420.dp)
    }

    private object Host : OverdubHost() {
        override val hostId = "nucleus-test"
        override val nFns = 0

        override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = Unit

        override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
    }
}
