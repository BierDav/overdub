@file:OptIn(ExperimentalComposeUiApi::class, InternalComposeApi::class)

package at.quickme.overdub.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/** What hot reload calls for a change has to reach everything that real Compose UI shows. */
class InvalidateTest {
    // Stands for code that an update has changed: Compose does not see that it is another one.
    private var version = "a"
    private val shown = LinkedHashMap<String, String>()
    private var made = 0

    @Composable
    private fun Label(where: String) {
        val id = remember { ++made }
        val now = "$version $id"
        SideEffect { shown[where] = now }
        DisposableEffect(where) { onDispose { shown.remove(where) } }
        Box(Modifier.size(20.dp))
    }

    /** It is internal in overdub-dev, and this module has the real UI to try it. */
    private fun change(to: String) {
        version = to
        Class.forName("at.quickme.overdub.dev.HotReloaderKt")
            .getMethod("invalidateCompositions")
            .invoke(null)
    }

    private fun ids() = shown.mapValues { it.value.substringAfter(' ') }

    @Test
    fun rowsAndPopupsKeepTheirState() = runBlocking {
        lateinit var list: LazyListState
        val scene =
            ImageComposeScene(100, 100, coroutineContext = coroutineContext) {
                currentComposer.collectParameterInformation() // like rememberHotReloader
                list = rememberLazyListState()
                Column {
                    Label("root")
                    BoxWithConstraints { Label("box") }
                    LazyColumn(state = list) { items(50) { Label("row $it") } }
                }
                Popup { Label("popup") }
            }
        var time = 0L
        suspend fun draw() =
            repeat(6) {
                scene.render(++time * 16_000_000).close()
                yield()
            }
        draw()
        val before = ids()
        assertTrue(before.keys.containsAll(listOf("root", "box", "row 0", "popup")), "$before")

        change("b")
        draw()
        assertTrue(shown.values.all { it.startsWith("b ") }, "$shown")
        assertEquals(before, ids())

        // Compose keeps some rows that scroll away and shows them again later.
        launch { list.scrollToItem(20) }
        draw()
        change("c")
        draw()
        launch { list.scrollToItem(0) }
        draw()
        assertTrue("row 0" in shown && shown.values.all { it.startsWith("c ") }, "$shown")
        scene.close()
    }
}
