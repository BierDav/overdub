package at.quickme.overdub.ui

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt

/**
 * A toolkit that opens windows for Compose. Each has its own way to find the window around the
 * composition and to put another one beside it. Everything else about the bubble is the same.
 */
internal interface WindowHost {
    /** Whether the composition is in a window of this toolkit. The answer must not change. */
    @Composable fun isHere(): Boolean

    /** Opens the window of the [bubble] beside the one around the composition. */
    @Composable fun Beside(bubble: BubbleState)
}

private val hosts = listOfNotNull(AwtHost, nucleusHost())

@Composable
internal fun windowHost(): WindowHost? {
    var found: WindowHost? = null
    for (host in hosts) if (host.isHere() && found == null) found = host
    return found
}

/** What the bubble and its window tell each other, whichever toolkit the window is from. */
@Stable
internal class BubbleState(
    private val controls: Controls,
    private val content: @Composable (BubbleState) -> Unit,
) {
    /** What the window needs. It changes before the bubble grows and after it has shrunk. */
    var room by mutableStateOf(DpSize(bubbleIcon, bubbleIcon))
        private set

    var iconRight by mutableStateOf(true)
        private set

    var maxHeight by mutableStateOf(MAX_HEIGHT)
        private set

    /** Only then may the window have the keyboard. */
    val takesKeys
        get() = controls.page != Page.Closed

    var onRoom: () -> Unit = {}
    /** The size of the bubble itself, in every frame. */
    var onShape: (DpSize) -> Unit = {}

    fun resize(size: DpSize) {
        room = DpSize(size.width.value.roundToInt().dp, size.height.value.roundToInt().dp)
        onRoom()
    }

    /** Where the window belongs now. All in the same unit and from the same origin. */
    fun place(app: DpRect, screen: DpRect, titleHeight: Dp): DpRect {
        val place = placeBubble(app, screen, room, titleHeight)
        iconRight = place.iconRight
        maxHeight = minOf(MAX_HEIGHT, screen.height)
        return place.bounds
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        val escape = event.key == Key.Escape && event.type == KeyEventType.KeyDown
        if (escape) controls.back()
        return escape
    }

    @Composable fun Content() = content(this)

    private companion object {
        val MAX_HEIGHT = 640.dp
    }
}

internal data class BubblePlace(val bounds: DpRect, val iconRight: Boolean)

/**
 * Left of the app, otherwise right of it. An app that fills the screen has it inside its corner.
 * The side to which it grows leaves room for the controls, so the icon stays under the pointer.
 */
internal fun placeBubble(
    app: DpRect,
    screen: DpRect,
    size: DpSize,
    titleHeight: Dp,
): BubblePlace {
    val gap = 8.dp
    val left = app.left - gap - bubbleIcon
    val right = app.right + gap
    val (x, y) =
        when {
            left >= screen.left -> left to app.top
            right + bubbleIcon <= screen.right -> right to app.top
            else -> app.left + gap to app.top + titleHeight + gap
        }
    val fitsLeft = x + bubbleIcon - bubbleMenu >= screen.left
    val fitsRight = x + bubbleMenu <= screen.right
    val iconRight = fitsLeft && (x == left || !fitsRight)
    val start = if (iconRight) x + bubbleIcon - size.width else x
    val origin =
        DpOffset(
            start.coerceIn(screen.left, maxOf(screen.left, screen.right - size.width)),
            y.coerceIn(screen.top, maxOf(screen.top, screen.bottom - size.height)),
        )
    return BubblePlace(DpRect(origin, size), iconRight)
}
