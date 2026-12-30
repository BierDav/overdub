package at.quickme.overdub.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.LocalAwtWindow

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
    val dark = LocalDevDark.current ?: isSystemInDarkTheme()
    val current by
        rememberUpdatedState<@Composable (BubbleWindow) -> Unit> { window ->
            CompositionLocalProvider(LocalDevDark provides dark) {
                Bubble(
                    state,
                    build,
                    waitTrack,
                    window.iconRight,
                    window.maxHeight,
                    onRoom = window::resize,
                    onSize = window::shape,
                )
            }
        }
    val open = state.page != Page.Closed
    val window = remember(owner, state) { BubbleWindow(owner, state::back) { current(it) } }
    DisposableEffect(window) {
        window.start()
        onDispose(window::close)
    }
    LaunchedEffect(window, open) { window.takeKeys(open) }
}
