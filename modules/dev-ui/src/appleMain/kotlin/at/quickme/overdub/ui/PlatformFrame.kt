package at.quickme.overdub.ui

import androidx.compose.runtime.Composable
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
    MobileFrame(state, build, waitTrack, modifier, content = content)
}
