@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package at.quickme.overdub.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.*
import at.quickme.overdub.dev.*
import kotlin.test.*

class StatusIconsTest {
    /** Whether the icons are held over dark paint. `null` while the app has them. */
    private var overDark: Boolean? = null
    private var holds = 0
    private val icons = StatusIcons { dark ->
        assertNull(overDark, "the last hold has to end first")
        overDark = dark
        holds++
        AutoCloseable { overDark = null }
    }

    @Test
    fun `the icons follow the bar and return to the app beside a rail`() {
        var dark by mutableStateOf(true)
        var size by mutableStateOf(IntSize(280, 520))
        var shown by mutableStateOf(true)
        val state = Controls(DevServers(""), null)
        val window =
            object : WindowInfo {
                override val isWindowFocused = true
                override val containerSize
                    get() = size
            }
        render({
            CompositionLocalProvider(LocalDevDark provides dark, LocalWindowInfo provides window) {
                if (shown)
                    MobileFrame(state, "test", DevWaitTrack.Ticks, Modifier, icons = icons) {}
            }
        }) { frame ->
            frame()
            assertEquals(true, overDark)
            state.receive(DevActivity(DevPhase.BUILDING))
            frame()
            assertEquals(1, holds, "a new status must not give the icons away for a moment")
            dark = false
            frame()
            assertEquals(false, overDark)
            size = IntSize(520, 280)
            frame()
            assertNull(overDark)
            size = IntSize(280, 520)
            frame()
            assertEquals(false, overDark)
            shown = false
            frame()
            assertNull(overDark)
        }
    }

    @Test
    fun `a bar below the top leaves the icons to the app`() {
        var above by mutableStateOf(40.dp)
        render({
            Column {
                Spacer(Modifier.height(above))
                StatusBar(
                    DevActivity(DevPhase.LIVE),
                    "Studio Mac",
                    {},
                    Modifier,
                    WindowInsets(top = 24.dp),
                    DevWaitTrack.Ticks,
                    dark = true,
                    Placement.Top,
                    icons = icons,
                )
            }
        }) { frame ->
            frame()
            assertNull(overDark)
            above = 0.dp
            frame()
            assertEquals(true, overDark)
        }
    }

    private fun render(content: @Composable () -> Unit, test: (frame: () -> Unit) -> Unit) {
        val scene = ImageComposeScene(280, 520, Density(1f), content = content)
        var ms = 0L
        try {
            // The place of the bar is known only after the first frame.
            test {
                repeat(3) {
                    ms += 16L
                    scene.render(ms * 1_000_000L).close()
                }
            }
        } finally {
            scene.close()
        }
    }
}
