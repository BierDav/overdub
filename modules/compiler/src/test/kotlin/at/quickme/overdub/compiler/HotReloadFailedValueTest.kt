package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/** Top-level values run again when a change arrives, and any of them can throw. */
class HotReloadFailedValueTest {
    private val app = HotReloadTest()
    private val problems = app.problems

    private fun screens(vararg versions: String) = app.screens(*versions)

    @Test
    fun `the version before it goes on, and the next edit works`() {
        val app = { word: String, port: String ->
            """
            val port = "$port".toInt()
            $COUNTER
            @Composable fun App() { Counter("$word" + port) }
            """
        }
        assertEquals(
            listOf("a1 0", "a1 1", "b2 1", "b2 2", "b2 2", "b2 3", "d4 3", "d4 4"),
            screens(app("a", "1"), app("b", "2"), app("c", "x"), app("d", "4")),
        )
        assertEquals(
            listOf(
                "a start value failed with the change: " +
                    "java.lang.NumberFormatException: For input string: \"x\""
            ),
            problems,
        )
    }

    @Test
    fun `a value that can start only once is edited and restored`() {
        val app = { word: String, name: String ->
            """
            object Once { var n = 0; fun start(s: String): String { check(n++ == 0) { "started already" }; return s } }
            val name = Once.start("$name")
            $COUNTER
            @Composable fun App() { Counter("$word" + name) }
            """
        }
        assertEquals(
            listOf("ax 0", "ax 1", "ax 1", "ax 2", "cx 2", "cx 3"),
            screens(app("a", "x"), app("b", "y"), app("c", "x")),
        )
    }

    @Test
    fun `an update that also changes a class does not start the screen again`() {
        val app = { property: String, port: String ->
            """
            class D(val a: Int = 1$property)
            val port = "$port".toInt()
            $COUNTER
            @Composable fun App() { Counter("a" + port + D().a) }
            """
        }
        val more = ", val b: Int = 2"
        assertEquals(
            listOf("a11 0", "a11 1", "a11 1", "a11 2", "a31 0", "a31 1", "a31 1", "a31 2"),
            screens(app("", "1"), app(more, "x"), app(more, "3"), app(more, "y")),
        )
    }

    @Test
    fun `the installed app comes back if the version before it cannot start twice`() {
        assertEquals(
            listOf("x1,a 0", "x1,a 1", "y2,a 1", "y2,a 2") +
                listOf("x1,a 2", "x1,a 3", "z4,a 3", "z4,a 4"),
            screens(
                once("x", "1"),
                once("y", "2"),
                once("y", "q"),
                once("z", "4"),
            ),
        )
        assertEquals(1, problems.size)
    }

    @Test
    fun `going back from a crash skips a version that cannot start twice`() {
        val app = { name: String, more: String ->
            """
            $ONCE
            val name = Once.start("$name")
            @Composable fun App() {
                $more
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text(name + " ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("x 0", "x 1", "y 1", "y 2", "x 0", "x 1"),
            screens(
                app("x", ""),
                app("y", ""),
                app("z", "val a = remember { \"a\" }; if (a == \"a\") error(\"broken\")"),
            ),
        )
    }

    @Test
    fun `a crash is the reason, not what its second attempt repeats`() {
        val app = { name: String, broken: Boolean ->
            """
            $ONCE
            val name = Once.start("$name")
            $COUNTER
            @Composable fun App() { Counter(if ($broken) error("broken") else name) }
            """
        }
        assertEquals(
            listOf("x 0", "x 1", "x 1", "x 2"),
            screens(app("x", false), app("y", true)),
        )
        assertEquals(
            listOf("the UI crashed with the change: java.lang.IllegalStateException: broken"),
            problems,
        )
    }

    /** It starts when the screen reads it, and says in the second attempt only that it failed. */
    @Test
    fun `a value that only the update has`() {
        val app = { more: String, text: String ->
            """
            fun number(s: String) = s.toInt()
            $more
            $COUNTER
            @Composable fun Port() { Text("port " + $text) }
            @Composable fun App() { Port(); Counter("a") }
            """
        }
        assertEquals(
            listOf("port 1,a 0", "port 1,a 1", "port 1,a 1", "port 1,a 2"),
            screens(app("", "number(\"1\")"), app("val port = number(\"x\")", "port")),
        )
        assertEquals(
            listOf(
                "the UI crashed with the change: " +
                    "java.lang.NumberFormatException: For input string: \"x\""
            ),
            problems,
        )
    }

    /** Such as a saved value that does not fit at first, and a mistake behind it. */
    @Test
    fun `another crash in the second attempt is the reason`() {
        val app = { text: String ->
            """
            object Attempts { var n = 0 }
            $COUNTER
            @Composable fun Part() { Text($text) }
            @Composable fun App() { Part(); Counter("a") }
            """
        }
        assertEquals(
            listOf("p,a 0", "p,a 1", "p,a 1", "p,a 2"),
            screens(
                app("\"p\""),
                app("""if (Attempts.n++ == 0) error("saved") else error("mistake")"""),
            ),
        )
        assertEquals(
            listOf("the UI crashed with the change: java.lang.IllegalStateException: mistake"),
            problems,
        )
    }

    private fun once(name: String, port: String) =
        """
        $ONCE
        val name = Once.start("$name")
        val port = "$port".toInt()
        $COUNTER
        @Composable fun Word() { Text(name + port) }
        @Composable fun App() { Word(); Counter("a") }
        """

    private companion object {
        const val COUNTER =
            """
            @Composable fun Counter(text: String) {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text(text + " ${'$'}taps")
            }
            """

        /** Starts each value once, like a library that has to be set up only one time. */
        const val ONCE =
            """
            object Once {
                val seen = HashSet<String>()
                fun start(s: String): String { check(seen.add(s)) { "started already" }; return s }
            }
            """
    }
}
