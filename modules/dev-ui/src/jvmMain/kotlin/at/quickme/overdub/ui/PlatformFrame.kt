package at.quickme.overdub.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.awt.LocalAwtWindow
import java.awt.Frame
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.Window
import java.awt.event.*
import java.awt.geom.RoundRectangle2D
import javax.swing.JWindow

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal actual fun PlatformFrame(
    state: Controls,
    build: String,
    waitTrack: DevWaitTrack,
    tvMode: DevTvMode,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val owner = LocalAwtWindow.current
    if (owner == null) {
        MobileFrame(state, build, waitTrack, modifier, content = content)
        return
    }
    Box(modifier.fillMaxSize()) { content() }
    val dark = LocalDevDark.current == true
    val current by
        rememberUpdatedState<@Composable () -> Unit> {
            StatusBar(
                state.activity,
                state.detail,
                state::open,
                Modifier.fillMaxSize(),
                WindowInsets(0, 0, 0, 0),
                waitTrack,
                dark,
                Placement.Compact,
            )
        }
    DisposableEffect(owner) {
        val companion = CompanionWindow(owner) { current() }
        onDispose { companion.close() }
    }
    if (state.page != Page.Closed) DevSheet(state, build)
}

/** A child window follows its owner without taking keyboard focus from the app. */
private class CompanionWindow(private val owner: Window, content: @Composable () -> Unit) :
    ComponentAdapter(), WindowStateListener {
    private val panel = ComposePanel()
    private val window =
        JWindow(owner).apply {
            name = "Overdub controls"
            focusableWindowState = false
            isAutoRequestFocus = false
            contentPane.add(panel)
            setSize(212, 52)
            if (
                graphicsConfiguration.device.isWindowTranslucencySupported(
                    GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSPARENT
                )
            )
                shape =
                    RoundRectangle2D.Double(
                        0.0,
                        0.0,
                        width.toDouble(),
                        height.toDouble(),
                        24.0,
                        24.0,
                    )
        }

    init {
        panel.setContent(content)
        owner.addComponentListener(this)
        owner.addWindowStateListener(this)
        follow()
    }

    private fun follow() {
        if (!owner.isShowing || (owner is Frame && owner.extendedState and Frame.ICONIFIED != 0)) {
            window.isVisible = false
            return
        }
        val screen = owner.graphicsConfiguration
        val insets = owner.toolkit.getScreenInsets(screen)
        val available =
            Rectangle(screen.bounds).apply {
                x += insets.left
                y += insets.top
                width -= insets.left + insets.right
                height -= insets.top + insets.bottom
            }
        window.location =
            companionPosition(
                owner.bounds,
                available,
                window.width,
                window.height,
                owner.insets.top,
            )
        if (!window.isVisible) window.isVisible = true
    }

    override fun componentMoved(e: ComponentEvent) = follow()

    override fun componentResized(e: ComponentEvent) = follow()

    override fun componentShown(e: ComponentEvent) = follow()

    override fun componentHidden(e: ComponentEvent) = follow()

    override fun windowStateChanged(e: WindowEvent) = follow()

    fun close() {
        owner.removeWindowStateListener(this)
        owner.removeComponentListener(this)
        window.dispose()
    }
}

internal fun companionPosition(
    app: Rectangle,
    screen: Rectangle,
    width: Int,
    height: Int,
    titleHeight: Int,
): java.awt.Point {
    val gap = 10
    val maxX = (screen.x + screen.width - width).coerceAtLeast(screen.x)
    val maxY = (screen.y + screen.height - height).coerceAtLeast(screen.y)
    val right = app.x + app.width + gap
    val left = app.x - width - gap
    val bottom = app.y + app.height + gap
    val above = app.y - height - gap
    val inset = app.y + titleHeight + gap
    val (x, y) =
        when {
            right <= maxX -> right to inset
            left >= screen.x -> left to inset
            above >= screen.y -> (app.x + app.width - width) to above
            bottom <= maxY -> (app.x + app.width - width) to bottom
            else -> (app.x + app.width - width - gap) to inset
        }
    return java.awt.Point(x.coerceIn(screen.x, maxX), y.coerceIn(screen.y, maxY))
}
