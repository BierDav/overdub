package at.quickme.overdub.ui

import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.*
import java.awt.*
import java.awt.GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT
import java.awt.GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSPARENT
import java.awt.event.*
import java.awt.geom.RoundRectangle2D
import kotlin.math.roundToInt

/** Follows the window of the app. The keyboard stays with the app until the controls open. */
@OptIn(ExperimentalComposeUiApi::class)
internal class BubbleWindow(
    private val owner: Window,
    onEscape: () -> Unit,
    content: @Composable (BubbleWindow) -> Unit,
) : ComponentAdapter(), WindowStateListener {
    var iconRight by mutableStateOf(true)
        private set

    var maxHeight by mutableStateOf(MAX_HEIGHT.dp)
        private set

    private var room = Dimension(bubbleIcon.value.toInt(), bubbleIcon.value.toInt())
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
            setContent(
                onKeyEvent = {
                    val escape = it.key == Key.Escape && it.type == KeyEventType.KeyDown
                    if (escape) onEscape()
                    escape
                }
            ) {
                content(this@BubbleWindow)
            }
        }

    fun start() {
        owner.addComponentListener(this)
        owner.addWindowStateListener(this)
        follow()
    }

    fun resize(size: DpSize) {
        room = Dimension(size.width.value.roundToInt(), size.height.value.roundToInt())
        follow()
    }

    fun shape(size: DpSize) {
        if (!hasShape) return
        val width = size.width.value.toDouble()
        val corner = 2.0 * bubbleCorner.value
        val x = if (iconRight) dialog.width - width else 0.0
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
        val place = placeBubble(owner.bounds, available, room, owner.insets.top)
        iconRight = place.iconRight
        maxHeight = minOf(MAX_HEIGHT, available.height).dp
        if (dialog.bounds != place.bounds) dialog.bounds = place.bounds
        if (!dialog.isVisible) dialog.isVisible = true
    }

    override fun componentMoved(e: ComponentEvent) = follow()

    override fun componentResized(e: ComponentEvent) = follow()

    override fun componentShown(e: ComponentEvent) = follow()

    override fun componentHidden(e: ComponentEvent) = follow()

    override fun windowStateChanged(e: WindowEvent) = follow()

    fun close() {
        owner.removeWindowStateListener(this)
        owner.removeComponentListener(this)
        dialog.dispose()
    }

    private companion object {
        const val MAX_HEIGHT = 640
    }
}

private fun Component.takesKeys(): Component? =
    if (keyListeners.isNotEmpty()) this
    else (this as? Container)?.components?.firstNotNullOfOrNull { it.takesKeys() }

internal data class BubblePlace(val bounds: Rectangle, val iconRight: Boolean)

/**
 * Left of the app, otherwise right of it. An app that fills the screen has it inside its corner.
 * The side to which it grows leaves room for the controls, so the icon stays under the pointer.
 */
internal fun placeBubble(
    app: Rectangle,
    screen: Rectangle,
    size: Dimension,
    titleHeight: Int,
): BubblePlace {
    val gap = 8
    val icon = bubbleIcon.value.toInt()
    val menu = bubbleMenu.value.toInt()
    val left = app.x - gap - icon
    val right = app.x + app.width + gap
    val end = screen.x + screen.width
    val (x, y) =
        when {
            left >= screen.x -> left to app.y
            right + icon <= end -> right to app.y
            else -> app.x + gap to app.y + titleHeight + gap
        }
    val fitsLeft = x + icon - menu >= screen.x
    val fitsRight = x + menu <= end
    val iconRight = fitsLeft && (x == left || !fitsRight)
    val start = if (iconRight) x + icon - size.width else x
    val bounds =
        Rectangle(
            start.coerceIn(screen.x, maxOf(screen.x, end - size.width)),
            y.coerceIn(screen.y, maxOf(screen.y, screen.y + screen.height - size.height)),
            size.width,
            size.height,
        )
    return BubblePlace(bounds, iconRight)
}
