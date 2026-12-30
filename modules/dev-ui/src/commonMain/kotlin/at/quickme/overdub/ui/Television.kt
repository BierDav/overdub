package at.quickme.overdub.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** How the Android TV frame shares the screen and remote with its host. */
enum class DevTvMode {
    /** Show status and use Menu only when the focused app content leaves it unhandled. */
    Overlay,
    /** Let the app place [LocalOpenOverdubControls] in its own player or settings menu. */
    InApp,
    /** Suppress the status and panel during picture-in-picture playback. */
    Hidden,
}

internal val LocalTelevision = staticCompositionLocalOf { false }

/**
 * The status stays outside the D-pad focus order. Only an explicit menu action opens the dialog.
 */
@Composable
internal fun TelevisionFrame(
    state: Controls,
    build: String,
    waitTrack: DevWaitTrack,
    modifier: Modifier,
    mode: DevTvMode = DevTvMode.Overlay,
    content: @Composable () -> Unit,
) {
    val overlay = mode == DevTvMode.Overlay
    val hidden = mode == DevTvMode.Hidden
    val open = remember(state) { state::open }
    val surface = modifier.fillMaxSize()
    Box(if (overlay) surface.menuShortcut(open) else surface) {
        CompositionLocalProvider(LocalOpenOverdubControls provides if (hidden) null else open) {
            content()
        }
        if (overlay)
            Box(Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(32.dp)) {
                StatusBar(
                    state.activity,
                    state.detail,
                    state::open,
                    Modifier.width(232.dp)
                        .focusProperties { canFocus = false }
                        .clip(RoundedCornerShape(14.dp)),
                    WindowInsets(0, 0, 0, 0),
                    waitTrack,
                    LocalDevDark.current ?: isSystemInDarkTheme(),
                    Placement.Compact,
                )
            }
    }
    if (hidden && state.page != Page.Closed) LaunchedEffect(state.page) { state.close() }
    if (!hidden && state.page != Page.Closed) {
        Dialog(
            onDismissRequest = state::back,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            TelevisionPanel(state, build, showStatus = !overlay)
        }
    }
}

// A card can consume Menu down and pass the release through. Observe the start of
// each press, but only act if both events bubble back from the focused content.
@Composable
private fun Modifier.menuShortcut(open: () -> Unit): Modifier {
    var menuDown by remember { mutableStateOf(false) }
    return onPreviewKeyEvent {
        if (it.key == Key.Menu && it.type == KeyEventType.KeyDown) menuDown = false
        false
    }
        .onKeyEvent {
            if (it.key != Key.Menu) false
            else if (it.type == KeyEventType.KeyDown) {
                menuDown = true
                true
            } else if (it.type == KeyEventType.KeyUp && menuDown) {
                menuDown = false
                open()
                true
            } else false
        }
}

// Only saved servers have adjacent actions. Preserve cursor movement in text fields.
private fun Key.direction(page: Page): FocusDirection? =
    when (this) {
        Key.DirectionUp -> FocusDirection.Up
        Key.DirectionDown -> FocusDirection.Down
        Key.DirectionLeft -> if (page == Page.Servers) FocusDirection.Left else null
        Key.DirectionRight -> if (page == Page.Servers) FocusDirection.Right else null
        else -> null
    }

@Composable
private fun TelevisionPanel(state: Controls, build: String, showStatus: Boolean) {
    val colors = sheetColors()
    val inputMode = LocalInputModeManager.current
    val close = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    var actionFocused by remember { mutableStateOf(false) }
    MaterialTheme(colorScheme = colors, motionScheme = devMotion) {
        Box(
            Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Surface(
                modifier =
                    Modifier.width(372.dp).onPreviewKeyEvent {
                        val direction = it.key.direction(state.page)
                        when {
                            direction != null -> {
                                if (it.type == KeyEventType.KeyDown) focus.moveFocus(direction)
                                true
                            }
                            it.key == Key.Menu || it.key == Key.Back || it.key == Key.Escape -> {
                                if (it.type == KeyEventType.KeyUp) {
                                    if (it.key == Key.Menu) state.close() else state.back()
                                }
                                true
                            }
                            else -> false
                        }
                    },
                shape = RoundedCornerShape(22.dp),
                color = colors.surface,
                contentColor = colors.onSurface,
            ) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) {
                    SheetHeader(state::close, Modifier.focusRequester(close))
                    if (showStatus && state.page == Page.Session)
                        Hint("${state.activity.phase.title} · ${state.detail}")
                    key(state.page) {
                        Column(
                            Modifier.onFocusChanged { actionFocused = it.hasFocus }.focusGroup()
                        ) {
                            CompositionLocalProvider(LocalTelevision provides true) {
                                ControlsPage(state, build, state.page)
                            }
                        }
                    }
                }
            }
        }
        // Keep a surviving action focused when an edit arrives. If it disappeared,
        // re-enter the list. Confirmations always start on the safe close button.
        val phase = if (state.page == Page.Session) state.activity.phase else null
        LaunchedEffect(state.page, phase) {
            inputMode.requestInputMode(InputMode.Keyboard)
            withFrameNanos {}
            if (actionFocused && state.page == Page.Session) return@LaunchedEffect
            close.requestFocus()
            if (state.page == Page.Session || state.page == Page.Servers)
                focus.moveFocus(FocusDirection.Next)
        }
    }
}
