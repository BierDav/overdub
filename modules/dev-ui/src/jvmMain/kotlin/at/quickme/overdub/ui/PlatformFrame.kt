package at.quickme.overdub.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

@Composable
internal actual fun PlatformFrame(
    state: Controls,
    build: String,
    waitTrack: DevWaitTrack,
    tvMode: DevTvMode,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val host = windowHost()
    if (host == null) {
        MobileFrame(state, build, waitTrack, modifier, content = content)
        return
    }
    Box(modifier.fillMaxSize()) { content() }
    val dark = LocalDevDark.current ?: isSystemInDarkTheme()
    val current by
        rememberUpdatedState<@Composable (BubbleState) -> Unit> { bubble ->
            CompositionLocalProvider(LocalDevDark provides dark) {
                Bubble(
                    state,
                    build,
                    waitTrack,
                    bubble.iconRight,
                    bubble.maxHeight,
                    onRoom = bubble::resize,
                    onSize = { bubble.onShape(it) },
                )
            }
        }
    val bubble = remember(state) { BubbleState(state) { current(it) } }
    host.Beside(bubble)
}
