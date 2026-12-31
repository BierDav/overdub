package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/** Popups, dialogs and the rows of a LazyColumn have a composition of their own. */
class HotReloadNestedTest {
    private fun screens(vararg versions: String) =
        HotReloadTest().screens(*versions.map { ROW + it }.toTypedArray())

    @Test
    fun `a function that is on the screen and in a row`() {
        val app = { text: String ->
            """
            @Composable fun Label() { Text("$text") }
            @Composable fun App() { tap = { rowTap() }; Label(); Nested { Row("row") { Label() } } }
            """
        }
        assertEquals(
            listOf("a,a,row 0", "a,a,row 1", "b,b,row 1", "b,b,row 2"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `an edit keeps the state of a row`() {
        val app = { text: String ->
            """@Composable fun App() { tap = { rowTap() }; Nested { Part() } }
            @Composable fun Part() {
                var taps by remember { mutableStateOf(0) }
                rowTap = { taps++ }
                Text("$text ${'$'}taps")
            }"""
        }
        assertEquals(
            listOf("a 0", "a 1", "b 1", "b 2", "a 2", "a 3"),
            screens(app("a"), app("b"), app("a")),
        )
    }

    @Test
    fun `a constant argument in a row`() {
        val app = { text: String ->
            """
            @Composable fun Label(text: String) {
                val upper = remember(text) { text.uppercase() }
                Text(upper)
            }
            @Composable fun Part() { Row("row") { Label("$text") } }
            @Composable fun App() { tap = { rowTap() }; Label("$text"); Nested { Part() } }
            """
        }
        assertEquals(
            listOf("A,A,row 0", "A,A,row 1", "B,B,row 1", "B,B,row 2", "C,C,row 2", "C,C,row 3"),
            screens(app("a"), app("b"), app("c")),
        )
    }

    @Test
    fun `a row in content that the layout composes`() {
        val app = { text: String ->
            """
            @Composable fun Label() { Text("$text") }
            @Composable fun App() {
                tap = { rowTap() }
                Label()
                Late { Label(); Nested { Row("row") { Label() } } }
            }
            """
        }
        assertEquals(
            listOf("a,a,a,row 0", "a,a,a,row 1", "b,b,b,row 1", "b,b,b,row 2"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `one more remembered value starts only this function of a row again`() {
        val app = { more: String ->
            """
            @Composable fun Part() { $more Text("part") }
            @Composable fun App() { tap = { rowTap() }; Nested { Row("row") { Part() } } }
            """
        }
        assertEquals(
            listOf("part,row 0", "part,row 1", "new,part,row 1", "new,part,row 2"),
            screens(app(""), app("Text(remember { \"new\" });")),
        )
    }

    @Test
    fun `a crash in a row leaves the version before it`() {
        val app = { body: String ->
            """
            @Composable fun Part() { $body }
            @Composable fun App() { tap = { rowTap() }; Text("top"); Nested { Row("row") { Part() } } }
            """
        }
        assertEquals(
            listOf("top,a,row 0", "top,a,row 1", "top,a,row 1", "top,a,row 2") +
                listOf("top,b,row 2", "top,b,row 3"),
            screens(app("""Text("a")"""), app("""error("broken")"""), app("""Text("b")""")),
        )
    }

    private companion object {
        const val ROW =
            """
            var rowTap: () -> Unit = {}
            @Composable fun Row(name: String, content: @Composable () -> Unit) {
                var taps by remember { mutableStateOf(0) }
                rowTap = { taps++ }
                content()
                Text(name + " ${'$'}taps")
            }
            """
    }
}
