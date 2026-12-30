package at.quickme.overdub.ui

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration

@Composable
internal actual fun PlatformFrame(
    state: Controls,
    build: String,
    waitTrack: DevWaitTrack,
    tvMode: DevTvMode,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val type = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK
    if (type == Configuration.UI_MODE_TYPE_TELEVISION)
        TelevisionFrame(state, build, waitTrack, modifier, tvMode, content)
    else MobileFrame(state, build, waitTrack, modifier, content = content)
}
