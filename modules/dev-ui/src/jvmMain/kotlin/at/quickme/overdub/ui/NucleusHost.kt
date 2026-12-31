package at.quickme.overdub.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.LocalNucleusApplicationScope
import dev.nucleusframework.application.LocalNucleusWindow
import dev.nucleusframework.application.NucleusWindow
import dev.nucleusframework.window.styling.LocalTitleBarStyle
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.nucleusframework.window.tao.TaoMonitors
import dev.nucleusframework.window.tao.TaoWindow
import kotlin.math.abs
import kotlinx.coroutines.delay

/** Null without Nucleus. The app brings it, Overdub does not depend on it. */
internal fun nucleusHost(): WindowHost? =
    try {
        Class.forName("dev.nucleusframework.application.NucleusWindow", false, loader)
        NucleusHost
    } catch (_: ClassNotFoundException) {
        null
    }

private val loader = WindowHost::class.java.classLoader

private val isMac = System.getProperty("os.name").startsWith("Mac")

/** The windows of Nucleus. Tao opens them, and AWT must not start next to it. */
private object NucleusHost : WindowHost {
    /** On Wayland an app neither knows where its window is nor can it place another one. */
    @Composable
    override fun isHere(): Boolean {
        val window = LocalTaoWindow.current
        return remember(window) { window != null && window.canPlaceOnScreen }
    }

    @Composable
    override fun Beside(bubble: BubbleState) {
        val application = LocalNucleusApplicationScope.current
        val app = LocalNucleusWindow.current
        val appWindow = LocalTaoWindow.current ?: return
        val titleHeight = LocalTitleBarStyle.current.metrics.height
        val minimized by app.minimizedFlow.collectAsState()
        val fullscreen by app.fullscreenFlow.collectAsState()
        val focused by app.focusFlow.collectAsState()
        val place = remember(app, bubble) { NucleusPlace(app, appWindow, bubble) }
        DisposableEffect(place) {
            place.start()
            onDispose(place::close)
        }
        SideEffect { place.titleHeight = titleHeight }
        // The scale changes on another display, sometimes after the last move.
        LaunchedEffect(place, titleHeight, minimized, fullscreen, LocalDensity.current) {
            place.follow()
        }
        val visible = place.isKnown && !minimized && !fullscreen
        var owned by remember(place) { mutableStateOf(true) }
        DecoratedWindow(
            // Every window has to agree before the app can quit.
            onCloseRequest = { if (application.isQuitting) application.exitApplication() },
            state = place.state,
            visible = visible,
            title = "Overdub",
            // Without one Windows takes the width of a title bar with its buttons.
            minimumSize = DpSize(1.dp, 1.dp),
            resizable = false,
            minimizable = false,
            maximizable = false,
            focusable = bubble.takesKeys,
            alwaysOnTop = !owned && focused,
            undecorated = true,
            transparent = true,
            // On macOS this would take the icon of the whole app out of the Dock.
            hiddenFromDock = !isMac,
            onKeyEvent = bubble::onKeyEvent,
        ) {
            val window = LocalTaoWindow.current ?: return@DecoratedWindow
            val density = LocalDensity.current
            LaunchedEffect(place, window) { place.opened(window) }
            LaunchedEffect(place, density) { place.follow() }
            LaunchedEffect(window, visible) {
                if (!visible) return@LaunchedEffect
                // macOS shows a window as soon as it has an owner, and forgets the owner of a
                // hidden one. It has to be in its place before.
                delay(FRAMES)
                owned = NucleusOwner.set(window, appWindow)
            }
            LaunchedEffect(window, bubble.takesKeys) {
                if (bubble.takesKeys) {
                    window.setFocusable(true)
                    window.focus()
                }
            }
            // Windows also gives the keyboard to a window that it shows.
            LaunchedEffect(window, bubble.takesKeys, window.isFocused) {
                if (!bubble.takesKeys && window.isFocused) {
                    window.setFocusable(false)
                    app.requestFocus()
                }
            }
            bubble.Content()
        }
    }

    private const val FRAMES = 50L
}

/** Where the bubble is. Tao reports every move of the app's window. */
private class NucleusPlace(
    private val app: NucleusWindow,
    private val appWindow: TaoWindow,
    private val bubble: BubbleState,
) {
    val state = WindowState(position = WindowPosition.PlatformDefault, size = bubble.room)
    var isKnown by mutableStateOf(false)
        private set

    var titleHeight = 0.dp
    private var window: TaoWindow? = null
    private var isOpen = false

    fun start() {
        isOpen = true
        bubble.onRoom = ::follow
        // Tao has no public way to remove these. They end with the window.
        appWindow.onMoved { _, _ -> follow() }
        appWindow.onResized { _, _ -> follow() }
        follow()
    }

    /**
     * macOS moves it together with the app, also to where it has no room. And an older move that
     * Tao reports late replaces the position in [state].
     */
    fun opened(window: TaoWindow) {
        this.window = window
        window.onMoved { x, y ->
            follow()
            if (isMac) window.returnFrom(x / window.scaleFactor, y / window.scaleFactor)
        }
        follow()
        window.setInnerSize(state.size.width.value.toDouble(), state.size.height.value.toDouble())
    }

    /** Compose sees no change in [state] if the bubble has to stay where it was. */
    private fun TaoWindow.returnFrom(x: Float, y: Float) {
        val place = state.position
        if (abs(place.x.value - x) > 1 || abs(place.y.value - y) > 1)
            setOuterPosition(place.x.value.toDouble(), place.y.value.toDouble())
    }

    fun close() {
        isOpen = false
        bubble.onRoom = {}
    }

    fun follow() {
        if (!isOpen || app.isMinimized || app.isFullscreen) return
        val frame = app.boundsOnScreen()?.takeIf { it.width > 1 && it.height > 1 } ?: return
        val bounds =
            DpRect(DpOffset(frame.x.dp, frame.y.dp), DpSize(frame.width.dp, frame.height.dp))
        val scale = appWindow.scaleFactor
        val place = bubble.place(bounds, workArea(bounds, scale), titleHeight)
        // macOS has one coordinate system for all displays. Elsewhere it counts pixels, and Tao
        // multiplies with the scale of the window that moves.
        val ratio = if (isMac) 1f else scale / (window?.scaleFactor ?: scale)
        state.size = DpSize(place.width, place.height)
        state.position = WindowPosition(place.left * ratio, place.top * ratio)
        isKnown = true
    }

    /**
     * `TaoMonitors.forWindow` compares pixels. On macOS each display has pixels of its own size, so
     * it can name the wrong one.
     */
    private fun workArea(app: DpRect, scale: Float): DpRect {
        val screens =
            TaoMonitors.all(appWindow).map {
                if (isMac) it.boundsDp() to it.workAreaDp()
                else it.boundsDp(scale) to it.workAreaDp(scale)
            }
        return screens.maxBy { (screen, _) -> overlap(screen, app) }.second
    }
}

/** How much of the [app] is on this [screen]. */
internal fun overlap(screen: DpRect, app: DpRect): Float {
    val width = minOf(screen.right, app.right) - maxOf(screen.left, app.left)
    val height = minOf(screen.bottom, app.bottom) - maxOf(screen.top, app.top)
    return maxOf(width.value, 0f) * maxOf(height.value, 0f)
}
