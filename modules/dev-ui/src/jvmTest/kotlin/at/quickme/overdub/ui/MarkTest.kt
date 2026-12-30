@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package at.quickme.overdub.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.*
import at.quickme.overdub.dev.DevActivity
import at.quickme.overdub.dev.DevPhase.*
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.*

class MarkTest {
    @Test
    fun `the open corner stays clear as the tile returns to live`() {
        val sources = listOf(BUILD_FAILED, DISCONNECTED, OFF, CONNECTING, BUILDING, RESTORED)
        var live by mutableStateOf(false)
        val scene =
            ImageComposeScene(68 * sources.size, 68, Density(1f)) {
                Row {
                    for (start in sources) OverdubMark(
                        Color.Black,
                        if (live) LIVE else start,
                        Modifier.size(68.dp),
                    )
                }
            }
        try {
            scene.at(0)
            for (frame in 1..120) {
                live = frame <= 60
                val image = scene.at(frame * 8L)
                for ((i, start) in sources.withIndex()) {
                    // This point is inside the notch in both poses, just beyond the inner rim.
                    assertEquals(0, image.getRGB(i * 68 + 39, 28) ushr 24, "$start at frame $frame")
                }
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun `applying to live keeps the rim intact ahead of the tile`() {
        var phase by mutableStateOf(APPLYING)
        val scene =
            ImageComposeScene(68, 68, Density(1f)) {
                OverdubMark(Color.Black, phase, Modifier.size(68.dp))
            }
        try {
            scene.at(0)
            phase = LIVE
            var moved = false
            for (frame in 1..30) {
                val image = scene.at(frame * 8L)
                fun ink(x: Int) = image.getRGB(x, 67 - x) ushr 24
                // Follow the diagonal from the diamond to the upper-right rim.
                if (ink(40) > 240) {
                    moved = true
                    assertTrue(ink(49) > 240, "premature opening at frame $frame")
                    break
                }
            }
            assertTrue(moved)
        } finally {
            scene.close()
        }
    }

    @Test
    fun `off keeps the ring open after the tile moves out`() {
        var phase by mutableStateOf(LIVE)
        val scene =
            ImageComposeScene(68, 68, Density(1f)) {
                OverdubMark(Color.Black, phase, Modifier.size(68.dp))
            }
        try {
            var ms = 0L
            for (start in listOf(LIVE, APPLYING)) {
                phase = start
                repeat(3) {
                    scene.at(ms)
                    ms += 500L
                }
                phase = OFF
                repeat(35) { frame ->
                    val image = scene.at(ms)
                    ms += 16
                    if (frame >= 7)
                        assertEquals(0, image.getRGB(42, 26) ushr 24, "$start to Off, frame $frame")
                }
            }
        } finally {
            scene.close()
        }
    }

    private fun ImageComposeScene.at(ms: Long) =
        render(ms * 1_000_000L).use { image ->
            image.encodeToData()!!.use { ImageIO.read(ByteArrayInputStream(it.bytes)) }
        }

    @Test
    fun `a recovery interrupting a break keeps the spring inside the mark`() {
        var phase by mutableStateOf(LINKING)
        val scene =
            ImageComposeScene(68, 68, Density(1f)) {
                OverdubMark(Color.Black, phase, Modifier.size(68.dp))
            }
        try {
            scene.at(0)
            for (frame in 1..36) {
                phase = if (frame <= 6) CRASHED else APPLIED
                val image = scene.at(frame * 16L)
                for (i in 0..67) {
                    assertEquals(0, image.getRGB(i, 0) ushr 24, "top at frame $frame")
                    assertEquals(0, image.getRGB(67, i) ushr 24, "right at frame $frame")
                }
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun `the loading dot enters from above and the ring closes around it on apply`() {
        val scene =
            ImageComposeScene(204, 68, Density(1f)) {
                Row {
                    for (phase in listOf(DOWNLOADING, LINKING, APPLYING)) OverdubMark(
                        Color.Black,
                        phase,
                        Modifier.size(68.dp),
                    )
                }
            }
        try {
            val marks = scene.at(0)
            fun ink(column: Int, x: Int, y: Int) = marks.getRGB(column * 68 + x, y) ushr 24 > 128
            assertTrue(ink(0, 34, 14))
            assertFalse(ink(0, 34, 34))
            assertTrue(ink(1, 34, 34))
            assertFalse(ink(1, 34, 12))
            assertTrue(ink(2, 34, 34))
            assertTrue(ink(2, 34, 12))
        } finally {
            scene.close()
        }
    }

    @Test
    fun `reconnecting uses ticks by default`() {
        val scene =
            ImageComposeScene(180, 39, Density(1f)) {
                OverdubDevBar(
                    DevActivity(DISCONNECTED),
                    "Offline",
                    {},
                    insets = WindowInsets(0, 0, 0, 0),
                )
            }
        try {
            val image = scene.at(0)
            val paper = image.getRGB(4, 38)
            for (x in 9 until 180 step 9) {
                assertNotEquals(paper, image.getRGB(x, 38))
                assertEquals(paper, image.getRGB(x + 4, 38))
            }
        } finally {
            scene.close()
        }
    }
}
