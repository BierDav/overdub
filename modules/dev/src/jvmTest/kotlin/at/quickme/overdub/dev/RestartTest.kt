package at.quickme.overdub.dev

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.savedstate.SavedState
import androidx.savedstate.read
import androidx.savedstate.savedState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/** The part of a restart that needs no update: which values go on, and what the platform sees. */
class RestartTest {
    private lateinit var restart: Restart

    @Test
    fun `the platform saves the values of the app and gives them back`() {
        lateinit var count: MutableState<Int>
        val app = @Composable { count = rememberSaveable { mutableStateOf(0) } }
        show(SaveableStateRegistry(null) { true }, app) { count.value = 3 }
        show(SaveableStateRegistry(last) { true }, app) { assertEquals(3, count.value) }
    }

    @Test
    fun `values from before the rotation also survive a restart after it`() {
        lateinit var count: MutableState<Int>
        val app = @Composable { count = rememberSaveable { mutableStateOf(0) } }
        show(SaveableStateRegistry(null) { true }, app) { count.value = 3 }
        show(SaveableStateRegistry(last) { true }, app) { frame ->
            val before = count
            restart.startAgain(restart.plainValues())
            frame()
            assertEquals(3, count.value)
            restart.startAgain(null)
            frame()
            assertNotSame(before, count)
            assertEquals(0, count.value)
        }
    }

    @Test
    fun `what the platform cannot save fails like without hot reload`() {
        val error =
            assertFailsWith<IllegalArgumentException> {
                show(
                    SaveableStateRegistry(null) { it !is StringBuilder },
                    {
                        rememberSaveable<StringBuilder> { StringBuilder() }
                    },
                ) {}
            }
        assertEquals(true, error.message?.contains("cannot be saved"))
    }

    private class Own(val text: String)

    @Test
    fun `an object of the app starts again and the others keep their places`() {
        lateinit var all: List<MutableState<Any>>
        // In a loop they have the same key, so only the order tells them apart.
        val app =
            @Composable {
                all =
                    List(3) {
                        rememberSaveable { mutableStateOf(if (it == 1) Own("first") else it) }
                    }
            }
        show(null, app) { frame ->
            all.forEach { it.value = Own("second") }
            all[0].value = listOf("a", 'b', 1.5, mapOf("c" to true))
            all[2].value = 7
            restart.startAgain(restart.plainValues())
            frame()
            assertEquals(listOf("a", 'b', 1.5, mapOf("c" to true)), all[0].value)
            assertEquals("first", (all[1].value as Own).text)
            assertEquals(7, all[2].value)
        }
    }

    @Test
    fun `an object that saves another one in a map starts again as a whole`() {
        val saver =
            Saver<Own, Map<String, Any>>(
                { mapOf("text" to it.text, "self" to it) },
                { Own((it.getValue("self") as Own).text) },
            )
        lateinit var own: Own
        show(null, { own = rememberSaveable(saver = saver) { Own("first") } }) { frame ->
            val before = own
            restart.startAgain(restart.plainValues())
            frame()
            assertNotSame(before, own)
            assertEquals("first", own.text)
        }
    }

    @Test
    fun `what navigation saves goes on`() {
        lateinit var page: MutableState<SavedState?>
        val app = @Composable { page = rememberSaveable { mutableStateOf(null) } }
        show(null, app) { frame ->
            page.value = savedState { putString("route", "settings") }
            restart.startAgain(restart.plainValues())
            frame()
            assertEquals("settings", page.value?.read { getString("route") })
        }
    }

    @Test
    fun `an app that cannot save starts without values`() {
        val app = @Composable { rememberSaveable(saver = failing) { StringBuilder() } }
        // Compose also saves once to check the value
        show(null, { if (isOpen.value) app() }) { frame ->
            assertEquals(emptyMap(), restart.plainValues())
            isOpen.value = true
            frame()
            fails = true
            assertNull(restart.plainValues())
        }
    }

    private val isOpen = mutableStateOf(false)
    private var fails = false
    private val failing =
        Saver<StringBuilder, String>(
            { if (fails) error("cannot save") else "" },
            { StringBuilder() },
        )

    // What the platform had saved when the UI went away.
    private var last: SavedValues? = null

    private fun show(
        platform: SaveableStateRegistry?,
        app: @Composable () -> Unit,
        use: suspend (frame: suspend () -> Unit) -> Unit,
    ) = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val job =
            launch(clock, start = CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
        val ui = Composition(Nothing, recomposer)
        try {
            ui.setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides platform) {
                    restart = rememberRestart()
                    restart.Content(app)
                }
            }
            var time = 0L
            use {
                repeat(3) {
                    Snapshot.sendApplyNotifications()
                    yield()
                    clock.sendFrame(++time)
                    yield()
                }
            }
            last = platform?.performSave()
        } finally {
            ui.dispose()
            recomposer.cancel()
            job.join()
        }
    }

    private object Nothing : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit

        override fun insertBottomUp(index: Int, instance: Unit) = Unit

        override fun remove(index: Int, count: Int) = Unit

        override fun move(from: Int, to: Int, count: Int) = Unit

        override fun onClear() = Unit
    }
}
