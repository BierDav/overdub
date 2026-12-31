package at.quickme.overdub.ui

import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.LocalAwtWindow
import androidx.compose.ui.unit.*
import java.awt.*
import java.awt.GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT
import java.awt.GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSPARENT
import java.awt.event.*
import java.awt.geom.RoundRectangle2D
import kotlin.math.roundToInt

/** The windows of Compose itself. */
@OptIn(ExperimentalComposeUiApi::class)
internal object AwtHost : WindowHost {
    @Composable override fun isHere() = LocalAwtWindow.current != null

    @Composable
    override fun Beside(bubble: BubbleState) {
        val owner = LocalAwtWindow.current ?: return
        val window = remember(owner, bubble) { BubbleWindow(owner, bubble) }
        DisposableEffect(window) {
            window.start()
            onDispose(window::close)
        }
        LaunchedEffect(window, bubble.takesKeys) { window.takeKeys(bubble.takesKeys) }
    }
}

/** Follows the window of the app. The keyboard stays with the app until the controls open. */
@OptIn(ExperimentalComposeUiApi::class)
private class BubbleWindow(private val owner: Window, private val bubble: BubbleState) :
    ComponentAdapter(), WindowStateListener {
    private val device = owner.graphicsConfiguration.device
    private val isClear = device.isWindowTranslucencySupported(PERPIXEL_TRANSLUCENT)
    // Without a compositor Linux draws what is clear in black. A shape hides it, and lets clicks
    // through. Where the bubble has a background of its own, it only rounds the corners.
    private val hasShape =
        device.isWindowTranslucencySupported(PERPIXEL_TRANSPARENT) &&
            (!isClear || System.getProperty("os.name").startsWith("Linux"))

    private val dialog =
        ComposeDialog(owner, Dialog.ModalityType.MODELESS, owner.graphicsConfiguration).apply {
            name = "Overdub controls"
            title = "Overdub"
            isUndecorated = true
            isResizable = false
            focusableWindowState = false
            isAutoRequestFocus = false
            if (isClear) isTransparent = true
            setContent(onKeyEvent = bubble::onKeyEvent) { bubble.Content() }
        }

    fun start() {
        owner.addComponentListener(this)
        owner.addWindowStateListener(this)
        bubble.onRoom = ::follow
        bubble.onShape = ::shape
        follow()
    }

    private fun shape(size: DpSize) {
        if (!hasShape) return
        val width = size.width.value.toDouble()
        val corner = 2.0 * bubbleCorner.value
        val x = if (bubble.iconRight) dialog.width - width else 0.0
        dialog.shape =
            RoundRectangle2D.Double(x, 0.0, width, size.height.value.toDouble(), corner, corner)
    }

    /** A menu without the keyboard could not be closed with Escape, or take a link. */
    fun takeKeys(open: Boolean) {
        if (dialog.focusableWindowState == open) return
        val focused = dialog.isFocused
        dialog.focusableWindowState = open
        // The dialog would keep the keyboard for itself. Only its canvas passes it on to Compose.
        if (open) dialog.contentPane.takesKeys()?.requestFocus()
        else if (focused) owner.requestFocus()
    }

    private fun follow() {
        if (!owner.isShowing || (owner is Frame && owner.extendedState and Frame.ICONIFIED != 0)) {
            dialog.isVisible = false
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
        val place = bubble.place(owner.bounds.toDp(), available.toDp(), owner.insets.top.dp)
        val bounds = place.toAwt()
        if (dialog.bounds != bounds) dialog.bounds = bounds
        if (!dialog.isVisible) dialog.isVisible = true
    }

    override fun componentMoved(e: ComponentEvent) = follow()

    override fun componentResized(e: ComponentEvent) = follow()

    override fun componentShown(e: ComponentEvent) = follow()

    override fun componentHidden(e: ComponentEvent) = follow()

    override fun windowStateChanged(e: WindowEvent) = follow()

    fun close() {
        bubble.onRoom = {}
        bubble.onShape = {}
        owner.removeWindowStateListener(this)
        owner.removeComponentListener(this)
        dialog.dispose()
    }
}

/** AWT counts in the unit that Compose calls dp. */
private fun Rectangle.toDp() = DpRect(x.dp, y.dp, (x + width).dp, (y + height).dp)

private fun DpRect.toAwt() =
    Rectangle(
        left.value.roundToInt(),
        top.value.roundToInt(),
        width.value.roundToInt(),
        height.value.roundToInt(),
    )

private fun Component.takesKeys(): Component? =
    if (keyListeners.isNotEmpty()) this
    else (this as? Container)?.components?.firstNotNullOfOrNull { it.takesKeys() }
