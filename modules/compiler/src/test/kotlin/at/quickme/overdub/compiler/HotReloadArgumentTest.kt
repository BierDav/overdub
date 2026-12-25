package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

class HotReloadArgumentTest {
    @Test
    fun `a constant argument becomes a computed value`() {
        assertEquals(
            listOf("a 0", "a 1", "b 0", "b 1", "a 0", "a 1"),
            HotReloadTest().screens(app("\"a\""), app("word()"), app("\"a\"")),
        )
    }

    @Test
    fun `a computed argument becomes a constant`() {
        assertEquals(
            listOf("b 0", "b 1", "a 0", "a 1", "b 0", "b 1"),
            HotReloadTest().screens(app("word()"), app("\"a\""), app("word()")),
        )
    }

    @Test
    fun `a computed argument gives way to its default`() {
        fun version(argument: String) =
            app(argument).replace("label: String", "label: String = \"default\"")
        assertEquals(
            listOf("b 0", "b 1", "default 0", "default 1", "b 0", "b 1"),
            HotReloadTest().screens(version("word()"), version(""), version("word()")),
        )
    }

    @Test
    fun `an argument of a call added during hot reload becomes a computed value`() {
        val added = app("\"a\"")
        val installed = added.replace("Counter(\"a\")", "Text(\"empty\")")
        assertEquals(
            listOf("empty", "empty", "a 0", "a 1", "b 0", "b 1"),
            HotReloadTest().screens(installed, added, app("word()")),
        )
    }

    @Test
    fun `a computed argument next to a forwarded argument`() {
        fun version(argument: String) =
            app(argument)
                .replace("Counter(label: String)", "Counter(label: String, more: String)")
                .replace(
                    "fun App() { Counter($argument) }",
                    "fun Row(more: String) { Counter($argument, more) }",
                ) + "@Composable fun App() { Row(\"parent\") }"
        val shown = HotReloadTest().screens(version("\"a\""), version("word()"))
        assertEquals(listOf("a 0", "a 1", "b 0", "b 1"), shown)
    }

    @Test
    fun `a forwarded argument becomes a constant and back`() {
        fun version(argument: String) =
            app(argument).replace("fun App()", "fun Row(more: String)") +
                "@Composable fun App() { Row(\"parent\") }"
        assertEquals(
            listOf("parent 0", "parent 1", "a 0", "a 1", "parent 0", "parent 1"),
            HotReloadTest().screens(version("more"), version("\"a\""), version("more")),
        )
    }

    @Test
    fun `a default moves from one call to another`() {
        fun version(calls: String) =
            app("word()")
                .replace("label: String", "label: String = \"default\"")
                .replace("Counter(word())", calls)
        assertEquals(
            listOf("b 0,default 0", "b 0,default 1", "default 0,b 0", "default 0,b 1"),
            HotReloadTest()
                .screens(
                    version("Counter(word()); Counter()"),
                    version("Counter(); Counter(word())"),
                ),
        )
    }

    @Test
    fun `a computed key stays the same on the next tap`() {
        fun version(argument: String) =
            """
            fun word() = "b"
            val parent = mutableStateOf(0)
            @Composable fun Counter(label: String) {
                var taps by remember(label) { mutableStateOf(0) }
                tap = { taps++; parent.value++ }
                Text("${'$'}label ${'$'}taps")
            }
            @Composable fun App() {
                Text("parent ${'$'}{parent.value}")
                Counter($argument)
            }
            """
        assertEquals(
            listOf("parent 0,a 0", "parent 1,a 1", "parent 1,b 0", "parent 2,b 1"),
            HotReloadTest().screens(version("\"a\""), version("word()")),
        )
    }

    @Test
    fun `an explicit constant for an optional parameter keeps the surrounding state`() {
        fun version(call: String) =
            """
            @Composable fun Label(value: String = "default") { Text(value) }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                $call
            }
            """
        val original = version("Label(\"more\")")
        assertEquals(
            listOf("taps 0,more", "taps 1,more", "taps 1,more text", "taps 2,more text") +
                listOf("taps 2", "taps 3", "taps 3,more", "taps 4,more"),
            HotReloadTest()
                .screens(
                    original,
                    version("Label(\"more\" + \" text\")"),
                    version(""),
                    original,
                ),
        )
    }

    private fun app(argument: String) =
        """
        fun word() = "b"
        @Composable fun Counter(label: String) {
            var taps by remember { mutableStateOf(0) }
            tap = { taps++ }
            Text("${'$'}label ${'$'}taps")
        }
        @Composable fun App() { Counter($argument) }
        """
}
