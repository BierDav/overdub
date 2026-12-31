package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.assertAll

/**
 * A change in a function behind something that Compose keeps: the screen shows it, and no state is
 * lost. Every case goes from a to b to c and back to a, the installed version.
 */
class HotReloadRefreshTest {
    /** Every version once before and once after a tap, with the number of taps behind it. */
    private fun steps(vararg words: String) = words.flatMapIndexed { i, word ->
        listOf("$word $i", "$word ${i + 1}")
    }

    private fun check(
        body: String,
        more: String = "",
        show: (String) -> String = { it },
        app: (String) -> String = { word -> counter(word, body, more) },
    ) {
        val words = listOf("a", "b", "c", "a", "d")
        assertEquals(
            steps(*words.map(show).toTypedArray()),
            HotReloadTest().screens(*words.map(app).toTypedArray()).map { it.replace(",", " ") },
        )
    }

    private fun counter(word: String, body: String, more: String) =
        """
        fun word() = "$word"
        fun deep() = word() + "."
        $more
        @Composable fun App() {
            var taps by remember { mutableStateOf(0) }
            tap = { taps++ }
            $body
            Text("${'$'}taps")
        }
        """

    @Test fun `a remembered value`() = check("Text(remember { word() })")

    @Test
    fun `a remembered value behind two functions`() =
        check("Text(remember { deep() })", show = { "$it." })

    @Test
    fun `a remembered value from a local value and a local function`() =
        check(
            """
            val first = word()
            fun second() = word()
            Text(remember { first + second() })
            """,
            show = { it + it },
        )

    @Test
    fun `a remembered value behind an interface`() =
        check(
            "val s: Say = Real; Text(remember { s.say() })",
            "interface Say { fun say(): String }\nobject Real : Say { override fun say() = word() }",
        )

    @Test
    fun `a remembered value with a key`() =
        check("val r = remember(taps / 100) { word() + taps / 100 }; Text(r)", show = { it + "0" })

    @Test
    fun `a derived state`() =
        check(
            "val d by remember { derivedStateOf { word() + taps / 100 } }; Text(d)",
            show = { it + "0" },
        )

    @Test
    fun `a remembered theme above a screen with state`() =
        check("") {
            """
            fun word() = "$it"
            @Immutable class Theme { val title = word() }
            @Composable fun Screen() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("${'$'}taps")
            }
            @Composable fun App() { val theme = remember { Theme() }; Text(theme.title); Screen() }
            """
        }

    @Test
    fun `a remembered value from a top-level value`() =
        check("Text(remember { words }.first())", "val words = listOf(word())")

    @Test fun `a list builder`() = check("Rows { row(word()) }", ROWS)

    @Test
    fun `a list builder that captures something`() =
        check("val n = taps / 100; Rows { row(word() + n) }", ROWS, show = { it + "0" })

    @Test
    fun `a list builder that Compose does not keep`() =
        check("Rows(@DontMemoize { row(word()) })", ROWS)

    @Test
    fun `the rows of a list`() =
        check(
            "Lazy { item { Text(word()) }; item { Text(remember { word() }) } }",
            LAZY,
            { "$it $it" },
        )

    @Test
    fun `the rows of a list that capture something`() =
        check(
            "val n = taps / 100; Lazy { item { Text(word() + n + remember { mutableStateOf(taps) }.value) } }",
            LAZY,
            show = { it + "00" },
        )

    @Test fun `content of a later layout`() = check("Late { Text(word()) }")

    @Test
    fun `a list in content that a val keeps`() =
        check(
            "content(); Page.content()",
            """
            $ROWS
            val content: @Composable () -> Unit = { Rows { row(word()) } }
            // Compose does not keep this lambda itself, like all of them on iOS.
            object Page { val content: @Composable () -> Unit = { Rows(@DontMemoize { row(word()) }) } }
            """,
            show = { "$it $it" },
        )

    @Test
    fun `a value that comes from a default argument`() =
        check(
            "Text(remember { Theme() }.title + remember { label() })",
            "@Immutable class Theme(val title: String = word())\nfun label(text: String = word()) = text",
            show = { it + it },
        )

    @Test
    fun `a value that belongs to the group of the caller`() =
        check(
            "Text(rememberMore()); Lazy { item { Text(rememberWord()) } }",
            """
            $LAZY
            @Composable fun rememberWord() = remember { word() }
            @Composable fun rememberMore() = rememberWord() + "."
            """,
            show = { "$it. $it" },
        )

    @Test fun `a drawing`() = check("Box(draw { word() })", DRAWING)

    @Test
    fun `a drawing that captures something`() =
        check("val n = taps / 100; Box(draw { word() + n })", DRAWING, show = { it + "0" })

    @Test
    fun `a drawing that Compose does not keep`() =
        check("Box(draw(@DontMemoize { word() }))", DRAWING)

    @Test
    fun `inside of content that Compose moves out`() =
        check("", show = { "$it $it $it" }) {
            """
            fun word() = "$it"
            $ROWS
            $DRAWING
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() {
                Frame {
                    var taps by remember { mutableStateOf(0) }
                    tap = { taps++ }
                    Text(remember { word() })
                    Rows { row(word()) }
                    Frame { Box(draw { word() }) }
                    Text("${'$'}taps")
                }
            }
            """
        }

    @Test
    fun `with the changed function in another module`() {
        fun version(word: String, say: String = "x") =
            """
            // MODULE: core
            ${HotReloadTest.NODES}
            var tap: () -> Unit = {}
            fun word() = "$word"
            fun label(text: String = word()) = text
            @Composable fun rememberLabel() = remember { label() }
            interface Say { fun say(): String }
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun Said(s: Say) { Text(remember { s.say() }) }
            // MODULE: app(core)
            $ROWS
            object Real : Say { override fun say() = "$say" }
            fun deep() = word()
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text(remember { deep() })
                Text(remember { label() })
                Rows { row(word()) }
                Frame { Text(remember { word() }) }
                Said(Real)
                Text(rememberLabel())
                Text("${'$'}taps")
            }
            ${HotReloadTest.SESSION}
            """
        val versions =
            listOf(version("a"), version("b"), version("c"), version("a"), version("d", "y"))
        val installed = Modules(versions[0])
        installed.compileHost()
        val updates =
            versions.drop(1).map {
                installed.compileUpdate(it, mode = "dev")
                installed.update.readBytes()
            }
        // The module core does not know who implements its interface, so its value stays old.
        assertEquals(
            steps("a,a,a,a,x,a", "b,b,b,b,x,b", "c,c,c,c,x,c", "a,a,a,a,x,a", "d,d,d,d,x,d"),
            HotReloadTest().screens(installed.loader(installed.host), updates).map {
                it.substringBeforeLast(',') + " " + it.substringAfterLast(',')
            },
        )
    }

    @Test
    fun `state stays what the user made of it`() =
        assertEquals(
            steps("a", "a", "a", "a"),
            screens("Text(remember { mutableStateOf(word()) }.value)", "", "a", "b", "c", "a"),
        )

    @Test
    fun `a value that can hold state stays old`() {
        val more =
            """
            class Holder(val text: String) { var n by mutableStateOf(0) }
            class Named(val own: String) { fun say() = own }
            fun counted(): () -> String { val own = word(); var n = 0; return { own + n++ / 100 } }
            """
        val body =
            """
            val list = remember { listOf(mutableStateOf(word())) }
            val holder = remember { Holder(word()) }
            val made = remember { counted() }
            val inside = remember { val own = word(); { own } }
            val derived by remember { val own = word(); derivedStateOf { own } }
            val say: () -> String = remember { Named(word())::say }
            Text(list[0].value + holder.text + made() + inside() + derived + say())
            """
        assertEquals(
            steps("aaa0aaa", "aaa0aaa", "aaa0aaa", "aaa0aaa"),
            screens(body, more, "a", "b", "c", "a"),
        )
    }

    @Test
    fun `content that cannot get a new value at the start of a file stays old`() =
        assertEquals(
            steps("a a", "a b", "a c", "a a"),
            screens(
                "content(); Text(word())",
                """
                $ROWS
                fun isThere() = (content as Any?) != null
                val early = isThere()
                val content: @Composable () -> Unit = { Rows { row(word()) } }
                """,
                "a",
                "b",
                "c",
                "a",
            ),
        )

    @Test
    fun `a composable function with a result, next to a changed one`() {
        val app = { word: String, label: String ->
            """
            fun word() = "$word"
            @Composable fun drawn(draw: () -> String) = remember(draw) { draw() }
            @Composable fun words() = remember { word() } + drawn { word() }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("$label " + words() + " " + taps)
            }
            """
        }
        assertEquals(
            listOf(
                "taps aa 0",
                "taps aa 1",
                "clicks bb 1",
                "clicks bb 2",
                "taps aa 2",
                "taps aa 3",
            ),
            HotReloadTest().screens(app("a", "taps"), app("b", "clicks"), app("a", "taps")),
        )
    }

    private fun title(title: String, app: String) =
        """
        fun key(n: Int) = n
        @Composable fun drawn(draw: () -> String) = remember(draw) { draw() }
        @Composable fun rememberTitle() = $title
        @Composable fun Title() {
            val before by remember { mutableStateOf("") }
            val title = rememberTitle()
            val after by remember { mutableStateOf("") }
            Text(before + title + after)
        }
        @Composable fun App() {
            $app
            var taps by remember { mutableStateOf(0) }
            tap = { taps++ }
            Text("${'$'}taps")
        }
        """

    /** The first update is like the installed app, as at the start of `overdub dev`. */
    private fun direct(app: String, vararg titles: String) =
        HotReloadTest()
            .screens(*(listOf(titles[0]) + titles).map { title(it, app) }.toTypedArray())
            .map { it.replace(",", " ") }

    @Test
    fun `an edit of a value in a function without a group`() {
        for (app in listOf("Text(rememberTitle())", "Title()")) for (value in
            listOf<(String) -> String>(
                { "remember { \"$it\" }" },
                { "drawn { \"$it\" }" },
                { "remember { \"$it\".take(9) } + remember { \"\" }" },
            )) assertEquals(
            steps("a", "a", "b", "c", "a"),
            direct(app, value("a"), value("b"), value("c"), value("a")),
        )
    }

    @Test
    fun `an edit of what a function without a group keeps only starts its caller anew`() {
        val one = "remember { \"a\" }"
        val cases =
            listOf<(String) -> String>(
                { "$one + remember { \"$it\" }" },
                { "remember(key(1)) { \"a$it\" }" },
                { "if (key(1) == 2) \"\" else remember { \"a$it\" }" },
                { "remember { mutableStateOf(\"a$it\") }.value" },
            )
        // every case fails for its own reason, so show them all
        assertAll(
            cases.flatMap { two ->
                val (b, c) = listOf(two("b"), two("c"))
                listOf(
                    { ->
                        val seen = direct("Title()", one, b, c, one)
                        assertEquals(steps("a", "a", "ab", "ac", "a"), seen, b)
                    },
                    { ->
                        assertEquals(steps("ab", "ab", "a", "ab"), direct("Title()", b, one, b), b)
                    },
                )
            }
        )
    }

    @Test
    fun `another key of the same kind in a function without a group keeps its caller`() {
        val (one, two) = listOf(1, 2).map { "remember(key($it)) { \"$it\" }" }
        assertEquals(steps("1", "1", "2", "1"), direct("Text(rememberTitle())", one, two, one))
    }

    @Test
    fun `an added call with a constant can go away again`() {
        val app = { header: String ->
            """
            @Composable fun Header(title: String) { Text(title) }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("${'$'}taps")
                $header
            }
            """
        }
        assertEquals(
            listOf("0", "1", "1,Hi", "2,Hi", "2", "3"),
            HotReloadTest().screens(app(""), app("Header(\"Hi\")"), app("")),
        )
    }

    @Test
    fun `an effect does not run again, and a running one calls the new function`() {
        val app = { word: String ->
            """
            fun word() = "$word"
            val beat = mutableStateOf(0)
            val said = mutableStateOf("-")
            var runs = 0
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++; beat.value++ }
                LaunchedEffect(Unit) { runs++; snapshotFlow { beat.value }.collect { said.value = word() + it } }
                Text(said.value + runs + " ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("a01 0", "a11 1", "a11 1", "b21 2", "b21 2", "c31 3", "c31 3", "a41 4"),
            HotReloadTest().screens(app("a"), app("b"), app("c"), app("a")),
        )
    }

    @Test
    fun `a click handler keeps the state when its function is undone`() {
        val app = { word: String ->
            """
            fun word() = "$word"
            val said = mutableStateOf("-")
            @Composable fun Button(onClick: () -> Unit) { SideEffect { tap = onClick } }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                Button { said.value = word(); taps++ }
                Text(said.value + " ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("- 0", "a 1", "a 1", "b 2", "b 2", "c 3", "c 3", "a 4"),
            HotReloadTest().screens(app("a"), app("b"), app("c"), app("a")),
        )
    }

    @Test
    fun `a remembered constant of the file`() =
        check(
            "",
            app = { word ->
                """
            val title = "$word"
            @Composable fun Title() { Text(remember { title }) }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Title()
                Text("${'$'}taps")
            }
            """
            },
        )

    @Test
    fun `a function that the update cannot contain keeps its old value`() {
        val stuck = { word: String ->
            HotReloadTest.source(
                """
            fun word() = "$word"
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            // The interpreter has nothing to lock here.
            @Synchronized @Composable fun Locked() {
                Text(remember { word() })
                Frame { Text(remember { word() }) }
            }
            @Composable fun Fresh() { Text(remember { word() }) }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Locked()
                Absent()
                Fresh()
                Text("${'$'}taps")
            }
            """
            ) +
                "\n// FILE: Absent.kt\n" +
                """
                private val sums = java.util.zip.CRC32()
                @Composable fun Absent() { Text(remember { word() } + sums.value) }
                """
        }
        val app = Build(stuck("a"), absent = listOf("java.util.zip"))
        app.compileHost()
        val updates =
            listOf("b", "c", "a").map {
                app.compilePatch(stuck(it), mode = "dev")
                app.patch.readBytes()
            }
        assertEquals(
            steps("a,a,a0,a", "a,a,a0,b", "a,a,a0,c", "a,a,a0,a"),
            HotReloadTest().screens(Compiler.classLoader(app.host), updates).map {
                it.substringBeforeLast(',') + " " + it.substringAfterLast(',')
            },
        )
    }

    @Test
    fun `a remembered value is no reason to refuse a change in another module`() {
        fun version(word: String) =
            """
            // MODULE: core
            ${HotReloadTest.NODES}
            fun word() = "$word"
            // MODULE: hidden(core)
            val content: @Composable () -> Unit = { Text(remember { word() }) }
            fun tabs() = listOf(content)
            @Composable fun rememberWord() = remember { word() }
            @Composable fun Hidden() { Text(remember { word() }); content(); Text(rememberWord()) }
            // PLAIN: between(hidden)
            fun between() = 1
            // MODULE: twin(core)
            fun twin() = 1
            // FILE: Same.kt
            private fun one() = 1
            // MODULE: app(core, between, twin)
            fun result() = "" + between() + twin() + word()
            // FILE: Same.kt
            @Composable fun Same() { Text(remember { word() }) }
            """
        val app = Modules(version("a"))
        app.compileHost()
        assertEquals("", app.tryUpdate(version("b"), mode = "dev"))
    }

    @Test
    fun `an update for users does not contain it`() {
        val source = { word: String ->
            composeApp(counter(word, "Text(remember { word() })", "var tap: () -> Unit = {}"))
        }
        val app = Build(source("a"))
        app.compileHost()
        val changed = app.compilePatch(source("b")).lines().filter { it.startsWith("  ~ ") }
        assertEquals(setOf("  ~ sample/word():kotlin.String"), changed.toSet())
        app.compilePatch(source("b"), mode = "dev")
        assertTrue("sample/App(" in app.compilePatch(source("b"), mode = "dev"))
    }

    @Test
    fun `it changes neither the shape of a function nor its arguments`() {
        val source = { word: String ->
            HotReloadTest.source(
                counter(
                    word,
                    "Text(remember { word() }); Text(\"always\"); Rows { row(word()) }",
                    ROWS,
                )
            ) +
                """
                fun groups(update: ByteArray) =
                    at.quickme.overdub.Overdub.parse(update, Host).groups.map { g ->
                        val arguments = g.installedCalls.filterValues { it != 0 }
                        val same = arguments.count { (name, hash) -> g.calls[name] == hash }
                        (g.slots == g.installedSlots).toString() + " " + (arguments.size - same)
                    }
                """
        }
        val app = Build(source("a"))
        app.compileHost()
        app.compilePatch(source("b"), mode = "dev")
        val groups =
            Compiler.classLoader(app.host).use {
                it.loadClass("sample.AppKt")
                    .getMethod("groups", ByteArray::class.java)
                    .invoke(null, app.patch.readBytes())
            }
        // Only the builder of the list and the remembered text count as other arguments.
        assertEquals(listOf("true 2"), groups)
    }

    private fun screens(body: String, more: String, vararg words: String) =
        HotReloadTest().screens(*words.map { counter(it, body, more) }.toTypedArray()).map {
            it.replace(",", " ")
        }

    private companion object {
        const val ROWS =
            """
            class Rows { val all = ArrayList<String>(); fun row(s: String) { all += s } }
            // Like LazyColumn: it keeps the rows until there is another builder.
            @Composable fun Rows(content: Rows.() -> Unit) {
                val latest by rememberUpdatedState(content)
                val rows by remember { derivedStateOf(referentialEqualityPolicy()) { Rows().apply(latest).all.joinToString("+") } }
                Text(rows)
            }
            """

        const val LAZY =
            """
            class Lazy { val all = ArrayList<@Composable () -> Unit>(); fun item(row: @Composable () -> Unit) { all += row } }
            // Like LazyColumn: the rows have a composition of their own.
            @Composable fun Lazy(content: Lazy.() -> Unit) {
                val latest by rememberUpdatedState(content)
                val rows by remember { derivedStateOf(referentialEqualityPolicy()) { Lazy().apply(latest).all } }
                val now = rows
                Late { now.forEach { it() } }
            }
            """

        const val DRAWING =
            """
            // Like drawBehind: the same lambda needs no new drawing.
            class Drawing(val draw: () -> String) {
                override fun equals(other: Any?) = other is Drawing && other.draw === draw
                override fun hashCode() = draw.hashCode()
            }
            fun draw(f: () -> String) = Drawing(f)
            @Composable fun Box(d: Drawing) { Text(remember(d) { d.draw() }) }
            """
    }
}
