@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package at.quickme.overdub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.*
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.dev.*
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.*

class LayoutTest {
    @Test
    fun `the mobile frame keeps hot reload and the app in the root composition`() {
        var sameComposition = false
        val scene =
            ImageComposeScene(520, 280, Density(1f)) {
                val root = currentComposer.composition
                OverdubDevFrame(Host) {
                    sameComposition = currentComposer.composition === root
                }
            }
        try {
            scene.render(0).close()
            assertTrue(sameComposition)
        } finally {
            scene.close()
        }
    }

    @Test
    fun `a link received in picture in picture waits for visible review`() {
        var mode by mutableStateOf(DevTvMode.Hidden)
        var handled = 0
        val scene =
            ImageComposeScene(520, 280, Density(1f)) {
                OverdubDevFrame(
                    Host,
                    tvMode = mode,
                    incomingLink = "a".repeat(64),
                    onLinkHandled = { handled++ },
                ) {}
            }
        try {
            scene.render(0).close()
            scene.render(100_000_000L).close()
            assertEquals(0, handled)
            mode = DevTvMode.InApp
            scene.render(200_000_000L).close()
            scene.render(300_000_000L).close()
            assertEquals(1, handled)
        } finally {
            scene.close()
        }
    }

    @Test
    fun `a wide mobile viewport gives the app the space to the right of the rail`() {
        val scene =
            ImageComposeScene(520, 280, Density(1f)) {
                OverdubDevFrame(Host) { Box(Modifier.fillMaxSize().background(Color.Red)) }
            }
        try {
            scene.render(0).use { image ->
                val pixels =
                    image.encodeToData()!!.use { ImageIO.read(ByteArrayInputStream(it.bytes)) }
                assertEquals(Color.Red.toArgb(), pixels.getRGB(100, 5))
                assertNotEquals(Color.Red.toArgb(), pixels.getRGB(4, 200))
                // Make room for a horizontal word below the mark, clear of the app.
                assertEquals(pixels.getRGB(4, 200), pixels.getRGB(53, 200))
                assertEquals(Color.Red.toArgb(), pixels.getRGB(60, 200))
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun `landscape progress rises through the left inset even in RTL`() {
        val state = Controls(DevServers(""), null)
        state.receive(DevActivity(DevPhase.DOWNLOADING, .5f))
        val scene =
            ImageComposeScene(520, 280, Density(1f)) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    LocalDevDark provides false,
                ) {
                    MobileFrame(
                        state,
                        "test",
                        DevWaitTrack.Ticks,
                        Modifier,
                        WindowInsets(left = 20.dp),
                    ) {
                        Box(Modifier.fillMaxSize().background(Color.Red))
                    }
                }
            }
        try {
            scene.render(0).close()
            scene.render(40_000_000L).close()
            scene.render(500_000_000L).use { image ->
                val pixels =
                    image.encodeToData()!!.use { ImageIO.read(ByteArrayInputStream(it.bytes)) }
                assertEquals(Tone.Busy.paper.toArgb(), pixels.getRGB(4, 10))
                assertNotEquals(pixels.getRGB(4, 10), pixels.getRGB(4, 270))
                assertEquals(pixels.getRGB(4, 270), pixels.getRGB(78, 270))
                assertNotEquals(pixels.getRGB(79, 10), pixels.getRGB(79, 270))
                assertEquals(Color.Red.toArgb(), pixels.getRGB(80, 270))
            }
        } finally {
            scene.close()
        }
    }

    private object Host : OverdubHost() {
        override val hostId = "layout-test"
        override val nFns = 0

        override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = Unit

        override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
    }
}
