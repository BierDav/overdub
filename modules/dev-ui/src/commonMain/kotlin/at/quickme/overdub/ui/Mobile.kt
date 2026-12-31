package at.quickme.overdub.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.*

@Composable
internal fun MobileFrame(
    state: Controls,
    build: String,
    waitTrack: DevWaitTrack,
    modifier: Modifier,
    safe: WindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
    icons: StatusIcons? = statusIcons(),
    content: @Composable () -> Unit,
) {
    // The reloader must invalidate the root composition, including the calling app.
    // BoxWithConstraints would move the entire session into a subcomposition.
    val window = LocalWindowInfo.current.containerSize
    val side = window.width > window.height
    val barInsets =
        safe.only(
            if (side) WindowInsetsSides.Left + WindowInsetsSides.Vertical
            else WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        )
    val used = safe.only(if (side) WindowInsetsSides.Left else WindowInsetsSides.Top)
    // Keep the content at the same composition site across window resizes.
    Layout(
        modifier = modifier.fillMaxSize(),
        content = {
            StatusBar(
                state.activity,
                state.detail,
                state::open,
                Modifier,
                barInsets,
                waitTrack,
                LocalDevDark.current ?: isSystemInDarkTheme(),
                if (side) Placement.Rail else Placement.Top,
                // Most of the icons are over the app next to a rail.
                icons = icons.takeUnless { side },
            )
            Box(Modifier.consumeWindowInsets(used)) { content() }
        },
    ) { children, constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val bar = children[0].measure(Constraints(maxWidth = w, maxHeight = h))
        val left = if (side) bar.width else 0
        val top = if (side) 0 else bar.height
        val app = children[1].measure(Constraints.fixed(w - left, h - top))
        layout(w, h) {
            app.place(left, top)
            bar.place(0, 0)
        }
    }
    if (state.page != Page.Closed) DevSheet(state, build, showStatus = side)
}
