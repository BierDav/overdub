package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * References such as `this::onEvent` that are in the update and in code that it does not change.
 */
class ReferencesTest {
    /**
     * Each program leaves something behind if one of its two sides changes. The build has to warn
     * exactly if the app with the update does something else than a native build.
     *
     * @param old in [app], what [new] takes the place of
     */
    private fun assertWarns(app: String, old: String, new: String, warns: Boolean = true) {
        val a = "$BUS\n$app"
        val b = "$BUS\n${app.replace(old, new)}"
        val build = Build(a)
        build.compileHost(UNIVERSAL)
        // like the Gradle plugin, which makes an update for all builds of a target
        val report = build.compilePatch(b, options = arrayOf(UNIVERSAL))
        assertEquals(warns, "warning: " in report, "$app\n$report")
        build.compilePatch(b)
        val native =
            Build(b).run {
                compile(host)
                run(host, patched = false)
            }
        assertEquals(warns, native != build.run(build.host, patched = true), app)
    }

    @Test
    fun `a listener that only one side changes`() {
        for ((add, remove) in SIDES) {
            val app =
                """
                val top = 1
                fun other() {}
                fun String.ext() {}
                fun interface Listener { fun on() }
                class Box(val n: Int = 0)
                class Screen {
                    val value = 1
                    fun on() {}
                    fun start(): String { $add; return "a" }
                    fun stop(): String { $remove; return "b" }
                }
                fun result() = Screen().run { start() + stop() + all.size + keys.size }
                """
            assertWarns(app, "\"b\"", "\"c\"")
            assertWarns(app, "\"a\"", "\"c\"")
            assertWarns(app, "return \"", "return \"x", warns = false)
        }
    }

    @Test
    fun `inline functions and default values belong to the caller`() {
        fun app(helpers: String, stop: String = "unreg()") =
            """
            fun on() {}
            $helpers
            fun start(): String { reg(); return "a" }
            fun stop(): String { $stop; return "b" }
            fun result() = start() + stop() + all.size
            """
        val inline = "inline fun reg() { all.add(::on) }\ninline fun unreg() { all.remove(::on) }"
        assertWarns(app(inline), "\"b\"", "\"c\"")
        assertWarns(app(inline), "return \"", "return \"x", warns = false)
        val default =
            "fun reg(l: () -> Unit = ::on) { all.add(l) }\nfun unreg(l: () -> Unit = ::on) { all.remove(l) }"
        assertWarns(app(default, "all.remove(::on)"), "\"b\"", "\"c\"")
        assertWarns(app(inline), "{ all.add(::on) }", "{ all.size; all.add(::on) }")
    }

    @Test
    fun `start values that no update replaces`() {
        fun app(classes: String, value: String) =
            """
            fun on() {}
            $classes
            fun start(): String { all.add($value); return "a" }
            fun stop(): String { all.remove(::on); return "b" }
            fun result() = start() + stop() + all.size
            """
        val enum = app("enum class E(val f: () -> Unit) { A(::on) }", "E.A.f")
        val parent = app("open class P(val f: () -> Unit)\nclass Q : P(::on)", "Q().f")
        val default = app("class Q(val f: () -> Unit = ::on)", "Q().f")
        for (it in listOf(enum, parent, default)) assertWarns(it, "\"b\"", "\"c\"")
        assertWarns(
            app("val handler: (() -> Unit)? = ::on", "handler!!"),
            "handler: (() -> Unit)?",
            "handler: () -> Unit",
        )
    }

    /**
     * The installed app calls the super constructor of an extended class, the update does the rest.
     */
    @Test
    fun `an extended class`() {
        fun app(classes: String, value: String) =
            """
            fun on() {}
            open class P(val f: () -> Unit)
            $classes
            fun start(): String { all.add($value); return "a" }
            fun stop(): String { all.remove(::on); return "b" }
            fun result() = start() + stop() + all.size
            """
        val more = "val n = 1" to "val n = 1; val m = 2"
        fun both(s: String) = s.replace("\"b\"", "\"c\"").replace(more.first, more.second)
        for (classes in
            listOf(
                "class Q : P(::on) { val n = 1 }",
                "class Q : P(::on) { val f2 = ::on; val n = 1 }",
            )) {
            val old = app(classes, "Q().f")
            assertWarns(old, old, both(old))
        }
        // the field gets its value from the update and is compared there
        val field = app("class Q { val f = ::on; val n = 1 }", "Q().f")
        assertWarns(field, field, both(field), warns = false)
        assertWarns(field, more.first, more.second)
    }

    @Test
    fun `a property that gets another type`() {
        val app =
            """
            fun on() {}
            val handler: (() -> Unit)? = ::on
            fun start(): String { all.add(handler!!); return "a" }
            fun stop(): String { all.remove(::on); return "b" }
            fun result() = start() + stop() + all.size
            """
        val new =
            app.replace("(() -> Unit)?", "() -> Unit").replace("!!", "").replace("\"b\"", "\"c\"")
        assertWarns(app, app, new, warns = false)
    }

    /**
     * With a new class in the update, each function with `x::class` runs from it on every device.
     * Here the type shows that it cannot meet the new class, so nothing else has changed it.
     */
    @Test
    fun `a function that always runs from an update for all builds`() {
        fun app(more: String) =
            """
            $BUS
            fun on() {}
            $more
            fun start(n: Number): String { all.add(::on); return "a" + (n::class == Int::class) }
            fun stop(): String { all.remove(::on); return "b" }
            fun result() = start(1) + stop() + all.size + more()
            """
        val build = Build(app("fun more() = 1"))
        build.compileHost(UNIVERSAL)
        val new = app("class New(val y: Int)\nfun more() = New(1).y")
        assertContains(build.compilePatch(new, options = arrayOf(UNIVERSAL)), "warning: ")
    }

    @Test
    fun `other ways to look for an equal one`() {
        fun app(helpers: String, start: String, stop: String) =
            """
            fun on() {}
            val map = HashMap<Any, Int>()
            $helpers
            fun start(): String { $start; return "a" }
            fun stop(): String { $stop; return "b" }
            fun result() = start() + stop() + all.size + keys.size + map.size
            """
        val default = "fun remove(l: () -> Unit = ::on) { all.remove(l) }"
        val inline = "inline val ref: () -> Unit get() = ::on"
        for (it in
            listOf(
                app(default, "all.add(::on)", "remove()"),
                app(inline, "all.add(ref)", "all.remove(ref)"),
                app("", "map.putIfAbsent(::on, 1)", "map.putIfAbsent(::on, 1)"),
                app("", "keys.addAll(listOf(::on))", "keys.addAll(listOf(::on))"),
            )) assertWarns(it, "\"b\"", "\"c\"")
    }

    @Test
    fun `two references on one line`() {
        val app =
            """
            fun on() {}
            fun start(): String { all.add(::on); return "a" }
            fun stop(x: Boolean): String { if (x) all.add(::on) else all.remove(::on); return "b" }
            fun result() = start() + stop(false) + all.size
            """
        assertWarns(app, "\"b\"", "\"c\"")
    }

    /** A replaced object does not take the classes in it along. */
    @Test
    fun `a class inside of a replaced object stays that of the app`() {
        val app =
            """
            fun on() {}
            object O { val x: Int; init { x = 1 }
                class In { fun start() { all.add(::on) } } }
            fun stop(): String { all.remove(::on); return "b" }
            fun result(): String { O.In().start(); return stop() + O.x + all.size }
            """
        fun more(s: String) =
            s.replace(
                "val x: Int; init { x = 1 }",
                "val x: Int; val y: String; init { x = 1; y = \"\" }",
            )
        assertWarns(more(app), "\"b\"", "\"c\"")
        assertWarns(
            app,
            "val x: Int; init { x = 1 }",
            "val x: Int; val y: String; init { x = 1; y = \"\" }",
            warns = false,
        )
    }

    @Test
    fun `the message names both places`() {
        val app =
            """
            class Box
            class Screen {
                fun on() {}
                fun start(): String { all.add(this::on); return "a" }
                fun stop(): String { all.remove(this::on); return "b" }
            }
            fun result() = Screen().run { start() + stop() + all.size }
            """
        val build = Build("$BUS\n$app")
        build.compileHost()
        val report = build.compilePatch("$BUS\n${app.replace("\"b\"", "\"c\"")}")
        val text =
            Regex(
                "warning: App.kt:(\\d+): the reference to on is not equal to the one at App.kt:(\\d+), "
            )
        val (changed, unchanged) = checkNotNull(text.find(report), { report }).destructured
        assertEquals(1, changed.toInt() - unchanged.toInt())
    }

    @Test
    fun `without a comparison it is only a note`() {
        fun app(mark: String) =
            """
            fun click() {}
            class Box
            @Composable fun removeButton(onClick: () -> Unit) { onClick() }
            fun button(onClick: () -> Unit): String { onClick(); return "b" }
            @Composable fun one() { removeButton(::click) }
            @Composable fun two(): String { removeButton(::click); return "$mark" }
            fun three() = button(::click)
            fun four() = listOf(::Box).size.toString() + button(::click) + "$mark"
            fun result() = three() + four()
            """
        val build = Build(app("a"))
        build.compileHost()
        val report = build.compilePatch(app("b"))
        assertContains(report, "note: App.kt:")
        assertContains(report, "the reference to click is not equal")
        assertFalse("warning" in report, report)
    }

    /** `by` gives the delegate a reference to the property in each accessor. */
    @Test
    fun `a delegated property is no reference of the app`() {
        fun app(mark: String) =
            """
            class Model { var name by kotlin.properties.Delegates.observable("a") { _, _, _ -> } }
            fun result() = Model().run { name = "$mark"; name }
            fun other() = Model().name
            """
        val build = Build(app("a"))
        build.compileHost()
        assertFalse("not equal" in build.compilePatch(app("b")))
    }

    private companion object {
        val UNIVERSAL = "universal" to "embed :app/desktop"
        const val BUS = "val all = ArrayList<Any>()\nval keys = HashSet<Any>()"

        /** Code that adds something and code that looks for it. */
        val SIDES =
            listOf(
                "all.add(this::on)" to "all.remove(this::on)",
                "all.add(this::value)" to "all.remove(this::value)",
                "all.add(::top)" to "all -= ::top",
                "all.add(::Box)" to "all.remove(::Box)",
                "all.add(\"\"::ext)" to "if (\"\"::ext in all) all.clear()",
                "all.add(::other)" to "if (all[0] == ::other) all.clear()",
                "all.add(Listener(this::on))" to "all.remove(Listener(this::on))",
                "keys.add(this::on)" to "keys.add(this::on)",
            )
    }
}
