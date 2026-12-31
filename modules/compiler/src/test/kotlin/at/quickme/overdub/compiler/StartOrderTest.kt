package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A start value like `12` is set in the order of the source, and code between can see that. If the
 * order changes, an update replaces the whole object. It cannot do that with a file.
 */
class StartOrderTest {
    private fun app(vararg lines: String, more: String = "", show: String = "count") =
        "object Stats {\n${lines.joinToString("\n")}\n$more\n}\nfun result() = \"\" + Stats.$show"

    @Test
    fun `an init block that writes moves before the start value`() {
        val count = "var count = 12"
        val start = "init { reset() }"
        for (reset in listOf("count = 24", "listOf(24).forEach { count = it }", "Sets().run()")) {
            val more =
                "private fun reset() { $reset }\nclass Sets : Runnable { override fun run() { count = 24 } }"
            assertPatchMatchesNative(app(count, start, more = more), app(start, count, more = more))
        }
    }

    @Test
    fun `an init block that reads moves before the start value`() {
        val count = "var count = 12"
        val start = "init { look() }"
        val seen = "val seen = ArrayList<Int>()"
        val more = "private fun look() { seen += count }"
        assertPatchMatchesNative(
            app(seen, count, start, more = more, show = "seen"),
            app(seen, start, count, more = more, show = "seen"),
        )
    }

    /** None of these calls names the function that reads it. */
    @Test
    fun `a start value that something reads in a roundabout way`() {
        val count = "var count = 12"
        val more =
            """
            fun read(i: Int) = count + i
            open class Reader { open fun read() = -1 }
            class Mine : Reader() { override fun read() = count }
            """
        val looks =
            listOf(
                "Mine().let { r: Reader -> r.read() }",
                "listOf(0).map(::read)",
                "listOf(0).joinToString { read(it).toString() }",
            )
        looks.parallelStream().forEach { look ->
            val seen = "val seen = \"\" + $look"
            assertPatchMatchesNative(
                app(count, seen, more = more, show = "seen"),
                app(seen, count, more = more, show = "seen"),
            )
        }
    }

    /** The function is somewhere else than its call, so the call does not say what it reads. */
    @Test
    fun `a start value that a kept function reads`() {
        val more =
            """
            class Mine(val read: () -> Int) : Runnable { override fun run() { last = count } }
            fun call(read: () -> Int) = read()
            fun callOf(read: () -> Int) = listOf(0).map { call(read) }
            fun theCount() = count
            class Later(make: () -> Int) { val v = make() }
            """
        val keep =
            """
            var last = -1
            var read: () -> Int = { -1 }
            var map: (Int) -> Int = { -1 }
            var any: Any = ""
            var task: Runnable = Runnable {}
            var quick: Runnable = Runnable {}
            val all = ArrayList<() -> Int>()
            val mine = arrayOfNulls<Mine>(1)
            init {
                read = { count }
                map = { count + it }
                any = read
                all += read
                mine[0] = Mine(read)
                task = Mine(read)
                quick = Runnable { last = count }
            }
            """
        val looks =
            listOf(
                "read()",
                "listOf(0).map(map)",
                "(any as () -> Int)()",
                "all[0]()",
                "run { val f = all[0]; f() }",
                "mine[0]!!.read()",
                "task.run().let { last }",
                "Thread(task).run().let { last }",
                "call { count }",
                "callOf { count }",
                "IntArray(1) { theCount() }[0]",
                "Later { count }.v",
                "quick.run().let { last }",
                "sequenceOf(1).map { count }.toList()",
                "listOf(2, 1).sortedWith(Comparator { a, b -> last = count; a - b }).let { last }",
            )
        val wrong =
            looks.parallelStream().map { look ->
                val seen = "val seen = \"\" + $look"
                val count = "var count = 12"
                runCatching {
                    assertPatchMatchesNative(
                        app(keep, count, seen, more = more, show = "seen"),
                        app(keep, seen, count, more = more, show = "seen"),
                        Build.DEFAULTS,
                    )
                }
                    .exceptionOrNull()
                    ?.let { "$look: ${it.message?.take(300)}" }
            }
        assertEquals(emptyList(), wrong.toList().filterNotNull())
    }

    @Test
    fun `a start value that is read through a class of another module`() {
        fun app(vararg lines: String) =
            """
            // MODULE: core
            open class Reader { open fun read() = -1 }
            // MODULE: app(core)
            object Stats {
                ${lines.joinToString("\n")}
                class Mine : Reader() { override fun read() = count }
            }
            fun result() = "" + Stats.seen
            """
        val count = "var count = 12"
        val seen = "val seen = Mine().let { r: Reader -> r.read() }"
        assertUpdateMatchesNative(app(count, seen), app(seen, count))
    }

    /** They only keep the lambda, so it does not matter what it reads. */
    @Test
    fun `new start values with a lambda that runs later`() {
        val count = "var count = 12\n"
        val new =
            """
            val actions = listOf<() -> Unit>({ count++ })
            val items = sequenceOf("x").map { it + count }
            fun result(): String { actions.first()(); return items.first() }
            """
        assertPatchMatchesNative(count + "fun result() = \"\"", count + new, Build.DEFAULTS)
    }

    /** Compose calls it when it shows something. */
    @Test
    fun `a new value that the content of a start value reads`() {
        fun app(text: String, new: String) =
            composeApp(
                """
                class Tab(val title: String, val content: @Composable () -> Unit)
                val home = Tab("home") { Home() }
                $new
                @Composable fun Home() { Text($text) }
                @Composable fun App() { Text(home.title); home.content() }
                """
            )
        assertPatchMatchesNative(
            app("\"old\"", ""),
            app("accent.trim() + more", "val accent = \"new\".trim()\nval more = accent.length"),
            Build.DEFAULTS,
        )
    }

    /** Every country is another call of the same constructor, and not another function. */
    @Test
    fun `a new value from a long list in another module`() {
        fun app(new: String, text: String) =
            """
            // MODULE: core
            class Country(val code: String, val name: String)
            object Countries {
                ${(1..250).joinToString("\n") { "val c$it = Country(\"$it\", \"Country $it\")" }}
            }
            // MODULE: app(core)
            $new
            fun result() = "a" + $text + Countries.c2.name
            """
        assertUpdateMatchesNative(app("", "1"), app("val home = Countries.c1", "home.name"))
    }

    /** What such a function does is known, so it is no reason to refuse the update. */
    @Test
    fun `new start values that call a function at once`() {
        val classes =
            """
            class MenuBuilder { val items = ArrayList<String>(); fun item(name: String) { items += name } }
            class Menu(build: MenuBuilder.() -> Unit = { item("empty") }) { val items = MenuBuilder().apply(build).items }
            val format = { x: Int -> "<" + x + ">" }
            fun <T> passOn(value: T, then: (T) -> Unit): T { again(value, then as (Any?) -> Unit); return value }
            fun <T> again(value: T, then: (T) -> Unit) { if (value == null) again(value, then as (T) -> Unit) else then(value) }
            sealed interface Tab { val title: String }
            data object Home : Tab { override val title = "home" }
            class Page(override val title: String) : Tab
            interface Shape { val size: Int }
            val prices = listOf(1, 2, 3)
            val tabs = listOf<Tab>(Home, Page("page"))
            val shapes = listOf(object : Shape { override val size = 5 })
            fun sum(all: List<Int>): Int { var s = 0; for (x in all) s += x; return s }
            fun sumOf(all: Iterable<Int>): Int { var s = 0; for (x in all) s += x; return s }
            val colors = mapOf("red" to 1, "blue" to 2)
            fun sumOfColors(): Int { var s = 0; for ((k, v) in colors) s += v + k.length; return s }
            fun numbered(): Int { var s = 0; for ((i, x) in prices.withIndex()) s += i * x; return s }
            fun label(x: Int, short: Boolean = false) = "l" + x + short
            fun countDown(n: Int, then: (Int) -> Unit) { if (n > 0) countDown(n - 1, then); then(n) }
            """
        val new =
            """
            val menu = Menu { item("Home") }
            val empty = Menu()
            val label = format(3)
            val config = passOn(ArrayList<Int>()) { it.add(2) }
            val total = sum(prices)
            val shown = tabs.map { it to true }.map { "<${'$'}it>".substringBefore('@').length + it.first.title.length }
            val sizes = buildList { for (s in shapes) add(s) }.map { it.size }
            val labels = prices.map(::label)
            val copied = ArrayList<Int>().also { prices.forEach(it::add) }
            val counted = ArrayList<Int>().also { all -> countDown(2) { all += it } }
            val sums = "" + sumOf(prices) + sumOfColors() + numbered()
            val names = colors.map { it.key + it.value }
            fun result() = "" + sums + names + menu.items + empty.items + label + config + total + shown.size + sizes + labels + copied + counted
            """
        assertPatchMatchesNative(
            classes +
                "fun result() = \"\" + Menu().items + format(1) + passOn(1) {} + sum(prices) + sumOf(prices) + sumOfColors() + numbered() + tabs + shapes + label(1) + countDown(1) {}",
            classes + new,
            Build.DEFAULTS,
        )
    }

    /** Each module says what its functions do, and the caller looks at the functions it gives. */
    @Test
    fun `functions of another module that call a function at once`() {
        fun app(text: String, start: String) =
            """
            // MODULE: core
            class Menu(build: ArrayList<Int>.() -> Unit) { val items = ArrayList<Int>().apply(build) }
            fun menu(build: ArrayList<Int>.() -> Unit) = Menu(build)
            fun countDown(n: Int, then: (Int) -> Unit) { if (n > 0) countDown(n - 1, then); then(n) }
            object Calls { var n = 0 }
            fun counted(how: () -> Unit = { Calls.n++ }) = how()
            // MODULE: app(core)
            $start
            fun result() = "$text" + menu {}.items + countDown(0) {} + counted {} + Calls.n
            """
        val new =
            "val first = menu {}.items\nval all = ArrayList<Int>().also { all -> countDown(2) { all.add(it) } }"
        assertUpdateMatchesNative(
            app("a", ""),
            app("b", new).replace("\" + menu {}", "\" + first + all + menu {}"),
        )
        for (start in listOf("counted()", "countDown(1) { Calls.n++ }")) assertContains(
            refusal(app("a", "val first = $start"), app("b", "")),
            "first was removed",
            message = start,
        )
    }

    @Test
    fun `a new start value behind an init block that writes it`() {
        assertPatchMatchesNative(
            app("init { reset() }", more = "fun reset() {}\nval count get() = 1"),
            app("init { reset() }", "var count = 12", more = "fun reset() { count = 24 }"),
        )
    }

    @Test
    fun `outside of classes`() {
        val count = "var count = 12"
        val other = "val other = listOf(24).onEach { count = it }"
        fun file(vararg lines: String) =
            lines.joinToString("\n") + "\nfun result() = \"\" + count + other"
        val app = Build(file(count, other))
        app.compileHost()
        val message = app.compilePatch(file(other, count), expectSuccess = false)
        assertContains(message, "the order of count and other changed")
    }

    /** An app with an object whose `count` has its value from [count] or from the init block. */
    private fun counting(count: String, start: String, show: String = "count") =
        """
        var calls = 0
        fun next() = ++calls
        class Box { var calls = 0 }
        val box = Box()
        fun Box.next() = ++calls
        fun theBox() = box
        fun change(b: Box) = b.also { it.calls = 5 }
        object Own { var n = 0; set(v) { field = v } }
        val boxes = listOf(box)
        class Holder(val box: Box = theBox())
        val names = ArrayList<Int>()
        fun give(b: Box, how: (Box) -> Unit) = how(b)
        fun touch(b: Box) { b.calls = 5 }
        val touching = ::touch
        enum class Level { LOW; var n = 0 }
        fun ran() = run { box }
        fun kept(): Box { val b = box; return b }
        class Session { private val log = names; init { log.add(1) }; val size = log.size }
        class Runner(val b: Box) { init { go() }; fun go() { b.calls = 3 } }
        fun empty(all: MutableList<Int>, how: (MutableList<Int>) -> Unit) = how(all)
        open class Base { open fun fill(b: Box) = 3 }
        class Five : Base() { override fun fill(b: Box): Int { b.calls = 3; return 3 } }
        fun five(): Base = Five()
        fun again(n: Int, how: (() -> Unit)?): Int {
            if (n > 0) again(n - 1, if (n > 5) how else ({}))
            (how ?: { box.calls = 4 })()
            return 3
        }
        fun fill(b: Box) { listOf(1).forEach { b.calls = 3 } }
        fun timed(what: () -> Unit) { repeat(1) { what() } }
        fun fillLater(b: Box) { timed { b.calls = 3 } }
        class Shelf(val items: MutableList<Int>)
        class Group { val items = ArrayList<Box>(); fun add(b: Box) { items.add(b) } }
        fun fillAll(all: Iterable<Box>): Int { for (b in all) b.calls = 3; return 3 }
        ${app(count, "init { $start }", show = show)} + calls + box.calls + Own.n + Level.LOW.n + names
        """

    private val setByBlock = counting("var count: Int", "count = 7")

    @Test
    fun `a start value of an object that goes away`() {
        val gone = counting("", "box", show = "toString().length.coerceAtMost(0)")
        val starts =
            listOf(
                "next()",
                "box.next()",
                "next().let { 5 }",
                "++Own.n",
                "++theBox().calls",
                "run { val b = theBox(); b.calls = 3; 3 }",
                "change(box).calls",
                "++boxes.first().calls",
                "++Holder(box).box.calls",
                "++Level.LOW.n",
                "++ran().calls",
                "++kept().calls",
                "run { give(box) { it.calls = 3 }; 3 }",
                "run { give(box, ::touch); 3 }",
                "run { give(box, touching); 3 }",
                "run { listOf(box, Box()).forEach { it.calls = 3 }; 3 }",
                "run { for (b in arrayOf(box)) b.calls = 3; 3 }",
                "run { var b = Box(); b = box; b.calls = 3; 3 }",
                "run { (try { box } finally {}).calls = 3; 3 }",
                "++Holder().box.calls",
                "run { listOf(names).forEach { it.add(1) }; names.size }",
                "run { listOf(names).first().add(1); names.size }",
                "Session().size",
                "Runner(box).let { 3 }",
                "listOf(1, 2).map(names::add).size",
                "run { empty(names, MutableList<Int>::clear); 3 }",
                "five().fill(box)",
                "again(1) { box.calls = 3 }",
                "again(1, null)",
                "run { val all = ArrayList<Box>(); all.add(box); all[0].calls = 3; 3 }",
                "run { fill(Box()); fill(box); 3 }",
                "run { fillLater(Box()); fillLater(box); 3 }",
                "run { listOf(names).forEach { it.add(1) }; 3 }",
                "run { listOf(Shelf(names)).forEach { it.items.add(1) }; 3 }",
                "run { timed { }; timed { box.calls = 3 }; 3 }",
                "run { Group().apply { add(box) }.items.forEach { it.calls = 3 }; 3 }",
                "run { fillAll(listOf(Box())); fillAll(boxes) }",
                "run { mapOf(1 to box).forEach { it.value.calls = 3 }; 3 }",
                "run { for ((i, b) in boxes.withIndex()) b.calls = 3; 3 }",
            )
        val wrong =
            starts.parallelStream().map { start ->
                val old = counting("var count = $start", "count += 1")
                runCatching {
                    for (new in listOf(setByBlock, gone)) assertPatchMatchesNative(
                        old,
                        new,
                        Build.DEFAULTS,
                    )
                }
                    .exceptionOrNull()
                    ?.let { "$start: ${it.message?.take(300)}" }
            }
        assertEquals(emptyList(), wrong.toList().filterNotNull())
    }

    /** There, the init block of the installed object is already over. */
    @Test
    fun `a start value of an object that goes away while the app runs`() {
        for (old in listOf("5", "\"ab\".length", "next()")) {
            val build = Build(counting("var count = $old", "count += 1"))
            build.compileHost()
            build.compilePatch(setByBlock)
            assertContains(build.runBeforeAndAfter(), Regex("^7"), old)
        }
        val build = Build(counting("var count = \"ab\".trim()", "count += \"c\""))
        build.compileHost()
        build.compilePatch(counting("lateinit var count: String", "count = \"seven\""))
        assertContains(build.runBeforeAndAfter(), Regex("^seven"))
    }

    @Test
    fun `a start value of a file that goes away`() {
        val calls = "object Calls { var n = 0; fun next() = ++n }\n"
        val first = "val first = Calls.next()"
        fun app(text: String, file: String) = "${calls}fun result() = \"$text\" + Calls.n\n$file"
        val other = "// FILE: Other.kt\n"
        val changes =
            listOf(
                app("a", "$other$first\nvar second = 1") to app("b", "${other}var second = 1"),
                // now without any property
                app("a", first) to app("b", ""),
                app("a", "$other$first\nfun more() = 1") to app("b", "${other}fun more() = 1"),
                app("a", other + first) to app("b", ""),
            )
        for ((old, new) in changes) {
            val build = Build(old)
            build.compileHost()
            val message = build.compilePatch(new, expectSuccess = false)
            assertContains(message, "first was removed, but computing it had an effect")
        }
    }

    /** They only change what nobody else has. */
    @Test
    fun `start values without an effect can go away`() {
        val classes =
            """
            class Config { var debug = false }
            class Model(val config: Config) { var n = 0 }
            val shared = Config()
            open class Base { open var n = 1 }
            class Mine : Base() { override var n = 2 }
            fun make(): Base = Mine()
            object Sizes { var size: Int; init { size = 3; reset() }; private fun reset() { size = 4 } }
            """
        val starts =
            listOf(
                "Config().apply { debug = true }",
                "make().apply { n = 3 }",
                "Sizes.size",
                "Model(shared).apply { n = 3 }",
                "Pair(Config(), 1).first.apply { debug = true }",
                "run { val c = Config(); c.debug = true; c }",
            )
        starts.parallelStream().forEach { start ->
            // only this module has the function that uses the classes, so they stay
            fun app(text: String, first: String) =
                "$classes\n$first\nfun result() = \"$text\" + Config().debug + make().n + Sizes.size"
            assertPatchMatchesNative(app("a", "val first = $start"), app("b", ""), Build.DEFAULTS)
        }
        fun app(text: String, first: String) =
            """
            // MODULE: core
            class Config { var debug = false }
            val shared = Config()
            fun theConfig() = shared
            // MODULE: app(core)
            $first
            fun result() = "$text" + Config().debug + theConfig().debug
            """
        assertUpdateMatchesNative(
            app("a", "val first = Config().apply { debug = true }"),
            app("b", ""),
        )
        for (config in listOf("shared", "theConfig()")) {
            val old = app("a", "val first = $config.apply { debug = true }")
            assertContains(refusal(old, app("b", "")), "first was removed")
        }
    }

    /** On the JVM it is there for others as soon as the constructor above it has run. */
    @Test
    fun `an object that others use while it starts`() {
        val old = "fun result() = \"\""
        fun new(above: String, stats: String) =
            """
            $above
            fun look(): String = if (current() == null) "absent" else "there"
            fun current(): Any? = Stats
            object Stats $stats
            fun result() = Stats.seen
            """
        val starts =
            listOf(
                new("", "{ val seen = look() }"),
                new("open class Base", ": Base() { val seen = look() }"),
                new("open class Base { val seen = look() }", ": Base()"),
                new("open class Base(val seen: String)", ": Base(look())"),
            )
        starts.parallelStream().forEach { assertPatchMatchesNative(old, it) }
    }

    /** Nothing can see any of these. */
    @Test
    fun `start values move and new ones come where nobody looks`() {
        val more = "val all = ArrayList<Int>()"
        val start = "init { all += 1 }"
        val a = app(more, "var count = 12", start, "val size = 3", "val word = \"a\"")
        val moved =
            app("val word = \"b\"", more, start, "var count = 12", "val size = 3", show = "word")
        assertPatchMatchesNative(a, moved)
        val new =
            app(
                more,
                "private const val LIMIT = 5",
                "var count = 12",
                start,
                "val size = 3",
                "private val more = 7",
                "val word = \"a\"",
                "val sum get() = count + LIMIT + more",
                show = "sum",
            )
        assertPatchMatchesNative(a, new)
        // the init block has a use for it, and it comes in front of that
        val used =
            app(
                more,
                "val first = 2",
                "var count = 12",
                "init { all += first }",
                "val size = 3",
                "val word = \"a\"",
                show = "all",
            )
        assertPatchMatchesNative(a, used)
    }
}
