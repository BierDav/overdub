@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package at.quickme.overdub.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.*
import java.awt.Point
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.*

class BubbleTest {
    private val screen = rect(0, 0, 1600, 1000)
    private val icon = DpSize(44.dp, 44.dp)
    private val menu = DpSize(344.dp, 400.dp)

    private fun rect(x: Int, y: Int, width: Int, height: Int) =
        DpRect(DpOffset(x.dp, y.dp), DpSize(width.dp, height.dp))

    @Test
    fun `the bubble is left of the app and grows away from it`() {
        val app = rect(500, 100, 800, 600)
        assertEquals(
            BubblePlace(rect(448, 100, 44, 44), true),
            placeBubble(app, screen, icon, 28.dp),
        )
        assertEquals(
            BubblePlace(rect(148, 100, 344, 400), true),
            placeBubble(app, screen, menu, 28.dp),
        )
    }

    @Test
    fun `the icon stays in place when only it fits next to the app`() {
        val app = rect(60, 100, 800, 600)
        assertEquals(
            BubblePlace(rect(8, 100, 44, 44), false),
            placeBubble(app, screen, icon, 28.dp),
        )
        assertEquals(
            BubblePlace(rect(8, 100, 344, 400), false),
            placeBubble(app, screen, menu, 28.dp),
        )
    }

    @Test
    fun `without room on the left it is on the right or inside of the app`() {
        val atTheEdge = rect(0, 100, 800, 600)
        assertEquals(rect(808, 100, 44, 44), placeBubble(atTheEdge, screen, icon, 28.dp).bounds)
        assertEquals(rect(8, 36, 44, 44), placeBubble(screen, screen, icon, 28.dp).bounds)
    }

    @Test
    fun `near the lower edge of the screen the controls move up`() {
        val app = rect(500, 800, 800, 200)
        assertEquals(600.dp, placeBubble(app, screen, menu, 28.dp).bounds.top)
    }

    @Test
    fun `the display of a window is the one with most of it`() {
        val second = rect(1600, -200, 1920, 1080)
        val across = rect(1500, 100, 800, 600)
        assertEquals(second, listOf(screen, second).maxBy { overlap(it, across) })
        assertEquals(0f, overlap(second, rect(100, 100, 800, 600)))
    }

    @Test
    fun `it shows the icon, on hover the status and after a click the controls`() {
        val state = Controls(DevServers(), "b".repeat(64))
        var room = DpSize.Zero
        val scene =
            ImageComposeScene(400, 640, Density(1f)) {
                CompositionLocalProvider(LocalDevDark provides false) {
                    Bubble(state, "test", DevWaitTrack.Ticks, true, 640.dp, { room = it }, {})
                }
            }
        var time = 0L
        fun settle(): BufferedImage {
            repeat(80) {
                time += 16_000_000L
                scene.render(time).close()
                Thread.sleep(5)
            }
            return scene.render(time).use { image ->
                image.encodeToData()!!.use { ImageIO.read(ByteArrayInputStream(it.bytes)) }
            }
        }
        try {
            val closed = settle()
            assertEquals(DpSize(44.dp, 44.dp), room)
            assertEquals(0, closed.getRGB(340, 22), "clear next to the icon")
            assertEquals(Tone.Quiet.paper.toArgb(), closed.getRGB(360, 22))

            scene.sendPointerEvent(PointerEventType.Enter, Offset(378f, 22f))
            val hovered = settle()
            assertEquals(DpSize(212.dp, 44.dp), room)
            assertNotEquals(0, hovered.getRGB(192, 22))
            assertEquals(closed.icon(), hovered.icon(), "the icon moved")

            scene.sendPointerEvent(PointerEventType.Press, Offset(378f, 22f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(378f, 22f))
            settle()
            assertEquals(Page.Servers, state.page)
            assertEquals(344.dp, room.width)
            assertTrue(room.height > 200.dp, "the controls are in the bubble: $room")

            state.close()
            scene.sendPointerEvent(PointerEventType.Exit, Offset(-5f, -5f))
            settle()
            assertEquals(DpSize(44.dp, 44.dp), room)
        } finally {
            scene.close()
        }
    }

    /** The edges of the icon. The background gets darker under the pointer. */
    private fun BufferedImage.icon(): Rectangle {
        val ink =
            (356 until 400)
                .flatMap { x -> (0 until 44).map { y -> Point(x, y) } }
                .filter { getRGB(it.x, it.y).let { rgb -> rgb != 0 && rgb and 0xff < 128 } }
        return Rectangle(ink.first()).apply { ink.forEach(::add) }
    }
}
