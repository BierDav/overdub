package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Changes that Compose does not notice by itself: it takes these lambdas and values for constant.
 */
class HotReloadLambdaTest {
    @Test
    fun `a remembered lambda uses a changed value and a changed function`() {
        val app = { word: String, sign: String ->
            """
            val said = mutableStateOf("")
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                val word = "$word"
                fun sign() = "$sign"
                val length = word.length + taps // Compose watches it, and it stays the same
                fun say() { said.value = (word + sign()).take(length + 2) }
                SideEffect(::say)
                Text("${'$'}{said.value} ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("a! 0", "a! 1", "b! 0", "b! 1", "b? 0", "b? 1", "a! 0", "a! 1"),
            screens(app("a", "!"), app("b", "!"), app("b", "?"), app("a", "!")),
        )
    }

    @Test
    fun `a changed text and a changed lambda in the content of another function`() {
        val app = { text: String, word: String ->
            """
            val said = mutableStateOf("")
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Frame {
                    Text("$text")
                    SideEffect { said.value = "$word" }
                }
                Text("${'$'}{said.value} ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("x,a 0", "x,a 1", "y,a 1", "y,a 2", "y,b 0", "y,b 1", "x,a 0", "x,a 1"),
            screens(app("x", "a"), app("y", "a"), app("y", "b"), app("x", "a")),
        )
    }

    @Test
    fun `a remembered lambda uses a changed text in content that was moved out`() {
        val app = { text: String ->
            """
            @Composable fun App() {
                var shown by remember { mutableStateOf<(@Composable () -> Unit)?>(null) }
                val body: @Composable () -> Unit = { Text("$text") }
                tap = { shown = body }
                Text("app")
                shown?.invoke()
            }
            """
        }
        assertEquals(
            listOf("app", "app,a", "app", "app,b", "app", "app,a"),
            screens(app("a"), app("b"), app("a")),
        )
    }

    @Test
    fun `a remembered lambda uses a changed local class`() {
        val app = { word: String ->
            """
            val said = mutableStateOf("")
            @Composable fun App() {
                class Action { init { said.value = "$word" } }
                tap = { Action() }
                Text("said ${'$'}{said.value}")
            }
            """
        }
        assertEquals(
            listOf("said ", "said a", "said a", "said b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `new content of another function keeps the state of the screen`() {
        val app = { more: String, text: String ->
            """
            fun cache() = "$text" // not the one of Compose
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun Part() { $more }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text(cache() + " ${'$'}taps")
                Part()
            }
            """
        }
        val more = "Frame { Text(\"new\") }"
        assertEquals(
            listOf("a 0", "a 1", "a 1,new", "a 2,new", "b 2,new", "b 3,new"),
            screens(app("", "a"), app(more, "a"), app(more, "b")),
        )
    }

    @Test
    fun `remembered lambdas that are not written there directly`() {
        val app = { word: String ->
            """
            val said = mutableStateOf("")
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() {
                val body = remember { @Composable { Text("$word") } }
                val word = "$word"
                tap = remember { val copy = word; { said.value = copy } }
                Text("said ${'$'}{said.value}")
                Frame(body)
            }
            """
        }
        assertEquals(
            listOf("said ,a", "said a,a", "said a,b", "said b,b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `content in an object`() {
        val app = { text: String ->
            """
            object Contents { val content: @Composable () -> Unit = { Text("$text") } }
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                Frame(Contents.content)
            }
            """
        }
        assertEquals(
            listOf("taps 0,a", "taps 1,a", "taps 1,b", "taps 2,b", "taps 2,c", "taps 3,c"),
            screens(app("a"), app("b"), app("c")),
        )
    }

    @Test
    fun `remembered values and a click handler inside of content in an object`() {
        val app = { word: String ->
            """
            val said = mutableStateOf("")
            object Contents {
                val content: @Composable () -> Unit = {
                    val word = "$word"
                    tap = { said.value = word }
                    Text(remember { "$word" } + said.value)
                    if (said.value == "never") Contents.content()
                }
            }
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() { Frame(Contents.content) }
            """
        }
        assertEquals(listOf("a", "aa", "ba", "bb"), screens(app("a"), app("b")))
    }

    @Test
    fun `new content in an object keeps the state of the screen`() {
        val app = { content: String, use: String ->
            """
            object Contents { $content }
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun Part() { $use }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                Part()
            }
            """
        }
        val content = { text: String ->
            "val content: @Composable () -> Unit = { Text(\"$text\") }"
        }
        assertEquals(
            listOf("taps 0", "taps 1", "taps 1,b", "taps 2,b", "taps 2,c", "taps 3,c"),
            screens(
                app("", ""),
                app(content("b"), "Frame(Contents.content)"),
                app(content("c"), "Frame(Contents.content)"),
            ),
        )
    }

    @Test
    fun `changed content next to a constant argument`() {
        val app = { text: String ->
            """
            @Composable fun Frame(start: Int, content: @Composable () -> Unit) {
                var taps by remember(start) { mutableStateOf(start) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                content()
            }
            @Composable fun App() { Frame(0) { Text("$text") } }
            """
        }
        assertEquals(
            listOf("taps 0,a", "taps 1,a", "taps 1,b", "taps 2,b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `changed content next to an argument that is passed on`() {
        val app = { text: String ->
            """
            @Composable fun Frame(title: String, content: @Composable () -> Unit) {
                var taps by remember(title) { mutableStateOf(0) }
                tap = { taps++ }
                Text("${'$'}title ${'$'}taps")
                val shown = remember(content) { content }
                shown()
            }
            @Composable fun Screen(title: String) { Frame(title) { Text("$text") } }
            @Composable fun App() { Screen("title") }
            """
        }
        assertEquals(
            listOf("title 0,a", "title 1,a", "title 1,b", "title 2,b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `undoing the removal of a call keeps the state`() {
        val app = { more: String ->
            """
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                $more
            }
            """
        }
        val more = "Text(\"more\")"
        assertEquals(
            listOf("taps 0,more", "taps 1,more", "taps 1", "taps 2", "taps 2,more", "taps 3,more"),
            screens(app(more), app(""), app(more)),
        )
    }

    @Test
    fun `a constant argument that was none in between`() {
        val app = { call: String ->
            """
            fun word() = "b"
            @Composable fun Label(text: String = "a", n: Int) { Text(remember(text) { text } + n) }
            @Composable fun App() { $call }
            """
        }
        assertEquals(
            listOf("a0", "a0", "b0", "b0", "a0", "a0"),
            screens(app("Label(\"a\", 0)"), app("Label(word(), 0)"), app("Label(\"a\", 0)")),
        )
        assertEquals(
            listOf("a0", "a0", "b0", "b0", "a0", "a0"),
            screens(app("Label(n = 0)"), app("Label(\"b\", n = 0)"), app("Label(n = 0)")),
        )
    }

    @Test
    fun `a call with more arguments than fit into three flags`() {
        val more = (3..30).joinToString { "p$it: Int = 0" }
        val app = { text: String ->
            """
            @Composable fun Label(start: Int, text: String, $more, end: Int) {
                Text(remember(text) { text } + start + end)
            }
            @Composable fun App() { Label(0, "$text", end = 0) }
            """
        }
        assertEquals(listOf("a00", "a00", "b00", "b00"), screens(app("a"), app("b")))
    }

    private fun screens(vararg versions: String) = HotReloadTest().screens(*versions)
}
