@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package at.quickme.overdub.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.*
import at.quickme.overdub.dev.DevActivity
import at.quickme.overdub.dev.DevPhase
import kotlin.test.*

class RemoteTest {
    @Test
    fun `the remote can still move when a build removes the focused snapshot action`() {
        val key = "a".repeat(64)
        val state = Controls(DevServers(), key)
        state.review(key, "Laptop")
        state.connect(assertNotNull(state.servers.pending))
        state.receive(DevActivity(DevPhase.LIVE))
        state.open()
        val scene =
            ImageComposeScene(960, 540, Density(1f)) {
                TelevisionFrame(state, "test", DevWaitTrack.Ticks, Modifier) {}
            }
        try {
            val remote = Remote(scene)
            remote.settle()
            state.receive(DevActivity(DevPhase.BUILDING))
            remote.settle()
            remote.press(Key.Enter)
            assertEquals(Page.Servers, state.page)
        } finally {
            scene.close()
        }
    }

    @Test
    fun `the remote opens controls and backs out without moving the app selection`() {
        val controls = Controls(DevServers(), "a".repeat(64))
        val selected = FocusRequester()
        var clicks = 0
        val scene =
            ImageComposeScene(960, 540, Density(1f)) {
                TelevisionFrame(controls, "test", DevWaitTrack.Ticks, Modifier) {
                    Box(Modifier.size(80.dp).focusRequester(selected).clickable { clicks++ })
                    LaunchedEffect(Unit) { selected.requestFocus() }
                }
            }
        try {
            val remote = Remote(scene)
            remote.settle()
            remote.press(Key.Menu)
            assertEquals(Page.Servers, controls.page)
            remote.press(Key.DirectionDown)
            remote.press(Key.Enter)
            assertEquals(Page.Add, controls.page)
            remote.press(Key.Escape)
            assertEquals(Page.Servers, controls.page)
            remote.press(Key.Enter)
            assertEquals(Page.Closed, controls.page)
            assertEquals(controls.builtIn, controls.servers.active?.key)
            assertEquals(0, clicks)
            remote.press(Key.Enter)
            assertEquals(1, clicks)
        } finally {
            scene.close()
        }
    }

    @Test
    fun `right moves from a saved server to forget and left returns to connect`() {
        val key = "a".repeat(64)
        val state = Controls(DevServers("$key\tStudio Mac\t"), null)
        val focus = FocusRequester()
        val scene =
            ImageComposeScene(960, 540, Density(1f)) {
                TelevisionFrame(state, "test", DevWaitTrack.Ticks, Modifier) {
                    Box(Modifier.size(80.dp).focusRequester(focus).clickable {})
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
            }
        try {
            val remote = Remote(scene)
            remote.settle()
            remote.press(Key.Menu)
            assertEquals(Page.Servers, state.page)
            remote.press(Key.DirectionRight)
            remote.press(Key.Enter)
            assertEquals(Page.Forget, state.page)
            remote.press(Key.Escape)
            remote.press(Key.DirectionRight)
            remote.press(Key.DirectionLeft)
            remote.press(Key.Enter)
            assertEquals(Page.Connect, state.page)
            assertNull(state.servers.active)
        } finally {
            scene.close()
        }
    }

    @Test
    fun `a player can own Menu down without opening Overdub on release`() {
        val state = Controls(DevServers(), null)
        val focus = FocusRequester()
        var reveals = 0
        val scene =
            ImageComposeScene(960, 540, Density(1f)) {
                TelevisionFrame(state, "test", DevWaitTrack.Ticks, Modifier) {
                    Box(
                        Modifier.size(80.dp)
                            .focusRequester(focus)
                            .onKeyEvent {
                                if (it.key == Key.Menu && it.type == KeyEventType.KeyDown) {
                                    reveals++
                                    true
                                } else false
                            }
                            .clickable {}
                    )
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
            }
        try {
            val remote = Remote(scene)
            remote.settle()
            remote.press(Key.Menu)
            assertEquals(1, reveals)
            assertEquals(Page.Closed, state.page)
        } finally {
            scene.close()
        }
    }

    @Test
    fun `player settings can open the panel without an overlay and picture in picture keeps the player composed`() {
        val state = Controls(DevServers(), null)
        var mode by mutableStateOf(DevTvMode.InApp)
        val focus = FocusRequester()
        var compositions = 0
        var opened = 0
        val scene =
            ImageComposeScene(960, 540, Density(1f)) {
                TelevisionFrame(state, "test", DevWaitTrack.Ticks, Modifier, mode) {
                    val open = LocalOpenOverdubControls.current
                    Box(
                        Modifier.fillMaxSize().focusRequester(focus).clickable {
                            if (open != null) {
                                opened++
                                open()
                            }
                        }
                    )
                    LaunchedEffect(Unit) {
                        compositions++
                        focus.requestFocus()
                    }
                }
            }
        try {
            val remote = Remote(scene)
            remote.settle()
            remote.press(Key.Menu)
            assertEquals(Page.Closed, state.page)
            remote.press(Key.Enter)
            assertEquals(1, opened)
            assertEquals(Page.Servers, state.page)
            mode = DevTvMode.Hidden
            remote.settle()
            assertEquals(Page.Closed, state.page)
            remote.press(Key.Enter)
            assertEquals(1, opened)
            mode = DevTvMode.InApp
            remote.settle()
            remote.press(Key.Enter)
            assertEquals(2, opened)
            assertEquals(Page.Servers, state.page)
            remote.press(Key.Escape)
            assertEquals(1, compositions)
        } finally {
            scene.close()
        }
    }

    private class Remote(val scene: ImageComposeScene) {
        private var time = 0L

        fun settle() {
            repeat(6) {
                time += 80_000_000L
                scene.render(time).close()
            }
        }

        fun press(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            settle()
        }
    }
}
