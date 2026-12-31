package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains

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
        ${app(count, "init { $start }", show = show)} + calls + box.calls + Own.n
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
            )
        starts.parallelStream().forEach { start ->
            for (new in listOf(setByBlock, gone)) assertPatchMatchesNative(
                counting("var count = $start", "count += 1"),
                new,
                Build.DEFAULTS,
            )
        }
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
