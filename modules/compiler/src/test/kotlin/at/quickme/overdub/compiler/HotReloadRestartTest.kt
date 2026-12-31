package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/** An update that replaces a class starts the whole UI again. Only `rememberSaveable` goes on. */
class HotReloadRestartTest {
    private val tries = HotReloadTest()

    private fun screens(vararg versions: String) =
        tries.screens(
            *versions.map { it.replace("saved {", "$SAVEABLE.rememberSaveable {") }.toTypedArray()
        )

    @Test
    fun `a new enum entry and every edit after it`() {
        val app = { entries: String, text: String ->
            """
            enum class Mode { $entries }
            @Composable fun App() {
                val saved = saved { mutableStateOf(0) }
                val lost = remember { mutableStateOf(0) }
                tap = { saved.value++; lost.value++ }
                Text("$text ${'$'}{saved.value} ${'$'}{lost.value} ${'$'}{Mode.entries.size}")
            }
            """
        }
        assertEquals(
            listOf("a 0 0 1", "a 1 1 1", "a 1 0 2", "a 2 1 2", "b 2 0 2", "b 3 1 2") +
                listOf("c 3 0 2", "c 4 1 2"),
            screens(app("A", "a"), app("A, B", "a"), app("A, B", "b"), app("A, B", "c")),
        )
    }

    @Test
    fun `values of a replaced class start again and their neighbours go on`() {
        val app = { entries: String ->
            """
            enum class Mode { $entries }
            class Own(val text: String)
            @Composable fun App() {
                val first = saved { mutableStateOf(0) }
                val mode = saved { mutableStateOf(Mode.A) }
                val own = saved { Own("own") }
                val list = saved { mutableStateOf(listOf<Any>()) }
                tap = { first.value++; mode.value = Mode.entries.last(); list.value += "x" }
                Text("${'$'}{first.value} ${'$'}{mode.value} ${'$'}{own.text} ${'$'}{list.value}")
            }
            """
        }
        assertEquals(
            listOf("0 A own []", "1 B own [x]", "1 A own [x]", "2 C own [x, x]"),
            screens(app("A, B"), app("A, B, C")),
        )
    }

    /** The version before it starts with such a value, too, so going back does not help. */
    @Test
    fun `a saved value that crashes the new version`() {
        val app = { entries: String, start: String, text: String ->
            """
            enum class Mode { $entries }
            fun number(s: String) = s.toInt().toString()
            @Composable fun App() {
                val saved = saved { mutableStateOf("$start") }
                tap = { saved.value += "2" }
                Text($text + " ${'$'}{Mode.entries.size}")
            }
            """
        }
        assertEquals(
            listOf("one 1", "one2 1", "1 2", "12 2"),
            screens(
                app("A", "one", "saved.value"),
                app("A, B", "1", "number(saved.value)"),
            ),
        )
        assertEquals(emptyList(), tries.problems)
    }

    @Test
    fun `a page that is not on the screen`() {
        val app = { entries: String ->
            """
            enum class Mode { $entries }
            @Composable fun App() {
                val page = saved { mutableStateOf(false) }
                val pages = $SAVEABLE.rememberSaveableStateHolder()
                tap = { page.value = false }
                if (page.value) Text("page ${'$'}{Mode.entries.size}")
                else pages.SaveableStateProvider("home") { Home { page.value = true } }
            }
            @Composable fun Home(open: () -> Unit) {
                val mode = saved { mutableStateOf(Mode.A) }
                val visits = saved { mutableStateOf(0) }
                tap = { visits.value++; open() }
                Text("home ${'$'}{visits.value} ${'$'}{mode.value}")
            }
            """
        }
        assertEquals(
            listOf("home 0 A", "page 1", "page 2", "home 1 A"),
            screens(app("A"), app("A, B")),
        )
    }

    private companion object {
        const val SAVEABLE = "androidx.compose.runtime.saveable"
    }
}
