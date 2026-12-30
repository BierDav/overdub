@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package at.quickme.overdub.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.*
import at.quickme.overdub.dev.*
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.*

class BarTest {
    @Test
    fun `failed and cancelled attempts reach the edge before fading`() {
        var phase by mutableStateOf(DevPhase.BUILDING)
        val progress = ReloadProgress()
        val scene =
            ImageComposeScene(1, 1, Density(1f)) {
                LaunchedEffect(phase) { progress.update(DevActivity(phase)) }
            }
        try {
            var ms = 0L
            fun frame() {
                ms += 16L
                scene.render(ms * 1_000_000L).close()
            }
            for (end in listOf(DevPhase.BUILD_FAILED, DevPhase.OFF, DevPhase.DISCONNECTED)) {
                phase = DevPhase.BUILDING
                repeat(25) { frame() }
                assertTrue(progress.fill.value > 0f && progress.fill.value < 1f)
                phase = end
                repeat(60) {
                    frame()
                    if (progress.opacity.value < 1f) assertEquals(1f, progress.fill.value, end.name)
                }
                assertEquals(0f, progress.opacity.value)
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun `a continuous stream of byte counts advances before the last packet`() {
        var activity by mutableStateOf(DevActivity(DevPhase.DOWNLOADING, 0f))
        val scene =
            ImageComposeScene(360, 72, Density(1f)) {
                OverdubDevBar(activity, "Studio Mac", {}, insets = WindowInsets(top = 24.dp))
            }
        try {
            repeat(40) {
                activity = DevActivity(DevPhase.DOWNLOADING, it / 50f)
                scene.render(it * 25_000_000L).close()
            }
            scene.render(1_000_000_000L).use { image ->
                val bar =
                    image.encodeToData()!!.use { ImageIO.read(ByteArrayInputStream(it.bytes)) }
                assertNotEquals(bar.getRGB(140, 4), bar.getRGB(359, 4))
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun `a build fills from the leading edge and success fills the last pixel before fading`() {
        var activity by mutableStateOf(DevActivity(DevPhase.BUILDING))
        val scene =
            ImageComposeScene(360, 72, Density(1f)) {
                OverdubDevBar(activity, "Studio Mac", {}, insets = WindowInsets(top = 24.dp))
            }
        try {
            fun render(ms: Long) =
                scene.render(ms * 1_000_000L).use { image ->
                    image.encodeToData()!!.use { ImageIO.read(ByteArrayInputStream(it.bytes)) }
                }
            render(0)
            render(40)
            val middle = render(1000)
            assertNotEquals(middle.getRGB(0, 4), middle.getRGB(359, 4))
            activity = DevActivity(DevPhase.APPLIED)
            render(1100)
            render(1120)
            val full = render(1400)
            assertEquals(full.getRGB(0, 4), full.getRGB(359, 4))
            render(1550)
            render(1580)
            val done = render(2200)
            assertNotEquals(full.getRGB(359, 4), done.getRGB(359, 4))
        } finally {
            scene.close()
        }
    }

    @Test
    fun `progress fills the bar and the status inset without moving the content`() {
        var activity by mutableStateOf(DevActivity(DevPhase.DOWNLOADING, .5f))
        val scene =
            ImageComposeScene(360, 120, Density(1f)) {
                Column {
                    OverdubDevBar(activity, "Studio Mac", {}, insets = WindowInsets(top = 24.dp))
                }
            }
        try {
            fun render(ms: Long) =
                scene.render(ms * 1_000_000L).use { image ->
                    image.encodeToData()!!.use { ImageIO.read(ByteArrayInputStream(it.bytes)) }
                }
            render(0)
            val bar = render(400)
            assertNotEquals(bar.getRGB(60, 8), bar.getRGB(300, 8))
            assertEquals(bar.getRGB(60, 8), bar.getRGB(60, 25))
            assertEquals(bar.getRGB(300, 8), bar.getRGB(300, 25))
            // The hairline sits over both the filled and unfilled parts.
            assertNotEquals(bar.getRGB(60, 8), bar.getRGB(60, 62))
            assertNotEquals(bar.getRGB(60, 62), bar.getRGB(300, 62))
            activity = DevActivity(DevPhase.REFUSED)
            render(500)
            render(520)
            val failed = render(1500)
            assertNotEquals(bar.getRGB(60, 8), failed.getRGB(60, 8))
            assertEquals(failed.getRGB(60, 8), failed.getRGB(300, 8))
        } finally {
            scene.close()
        }
    }
}
