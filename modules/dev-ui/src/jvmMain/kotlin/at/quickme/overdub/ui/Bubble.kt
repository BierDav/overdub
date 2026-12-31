package at.quickme.overdub.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay

internal val bubbleMenu = 344.dp
internal val bubbleCorner = 14.dp

private val dpSizes =
    TwoWayConverter<DpSize, AnimationVector2D>(
        { AnimationVector2D(it.width.value, it.height.value) },
        { DpSize(it.v1.dp, it.v2.dp) },
    )

/**
 * Only an icon until the pointer is on it. Then it shows the status, and after a click the
 * controls.
 *
 * @param onRoom the size that the window needs. It changes before the bubble grows and after it has
 *   shrunk, because a native window cannot follow an animation.
 * @param onSize the size of the bubble in every frame
 */
@Composable
internal fun Bubble(
    state: Controls,
    build: String,
    waitTrack: DevWaitTrack,
    iconRight: Boolean,
    maxHeight: Dp,
    onRoom: (DpSize) -> Unit,
    onSize: (DpSize) -> Unit,
) {
    val open = state.page != Page.Closed
    var inside by remember { mutableStateOf(false) }
    var hovered by remember { mutableStateOf(false) }
    LaunchedEffect(inside) {
        // A pointer that only crosses the edge should not make it flicker.
        if (!inside) delay(200)
        hovered = inside
    }
    var menuHeight by remember { mutableStateOf(0.dp) }
    val target =
        when {
            open -> DpSize(bubbleMenu, minOf(bubbleIcon + menuHeight, maxHeight))
            hovered -> DpSize(bubbleStatus, bubbleIcon)
            else -> DpSize(bubbleIcon, bubbleIcon)
        }
    val size = remember { Animatable(target, dpSizes) }
    LaunchedEffect(target) {
        onRoom(
            DpSize(
                maxOf(size.value.width, target.width),
                maxOf(size.value.height, target.height),
            )
        )
        size.animateTo(target, spring(stiffness = Spring.StiffnessMedium)) { onSize(value) }
        onRoom(target)
        onSize(target)
    }
    // Without this the controls would disappear before the bubble has closed.
    var page by remember { mutableStateOf(state.page) }
    if (open) page = state.page
    MaterialTheme(
        colorScheme = sheetColors(),
        motionScheme = devMotion,
        // Nucleus hands the theme of the app on to every window that is opened inside of it.
        shapes = Shapes(),
        typography = Typography(),
    ) {
        Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        when (awaitPointerEvent(PointerEventPass.Initial).type) {
                            PointerEventType.Exit -> inside = false
                            PointerEventType.Enter,
                            PointerEventType.Move -> inside = true
                        }
                    }
                }
            },
            contentAlignment =
                if (iconRight) AbsoluteAlignment.TopRight else AbsoluteAlignment.TopLeft,
        ) {
            Column(
                Modifier.size(size.value)
                    .clip(RoundedCornerShape(bubbleCorner))
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                StatusBar(
                    state.activity,
                    state.detail,
                    if (open) state::close else state::open,
                    Modifier,
                    WindowInsets(0, 0, 0, 0),
                    waitTrack,
                    LocalDevDark.current ?: isSystemInDarkTheme(),
                    if (iconRight) Placement.BubbleRight else Placement.BubbleLeft,
                    open,
                )
                if (open || size.value.height > bubbleIcon)
                    Menu(state, build, page, iconRight) { menuHeight = it }
            }
        }
    }
}

@Composable
private fun ColumnScope.Menu(
    state: Controls,
    build: String,
    page: Page,
    iconRight: Boolean,
    onHeight: (Dp) -> Unit,
) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        Box(
            Modifier.weight(1f)
                .atLeast(bubbleMenu, iconRight)
                .verticalScroll(rememberScrollState())
                .onSizeChanged { onHeight(with(density) { it.height.toDp() }) }
                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp)
        ) {
            AnimatedContent(
                page,
                transitionSpec = {
                    // The bubble itself moves to the new height.
                    fadeIn(devMotion.defaultEffectsSpec()) togetherWith
                        fadeOut(devMotion.fastEffectsSpec()) using
                        SizeTransform(clip = false) { _, _ -> snap() }
                },
            ) {
                ControlsPage(state, build, it)
            }
        }
    }
}
