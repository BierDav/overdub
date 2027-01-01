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
     * Each program leaves something behind if only one of its two sides runs from the update. The
     * build has to warn exactly if the app does something else than a native build.
     *
     * @param old in [app], what [new] takes the place of
     */
    private fun assertEqual(app: String, old: String, new: String, warns: Boolean = false) {
        val a = "$BUS\n$app"
        val b = "$BUS\n${app.replace(old, new)}"
        val build = Build(a)
        build.compileHost(UNIVERSAL)
        // like the Gradle plugin, which makes an update for all builds of a target
        val report = build.compilePatch(b, options = arrayOf(UNIVERSAL))
        assertEquals(warns, "warning: " in report, "$app\n$report")
        val ofOne = build.compilePatch(b)
        assertEquals(warns, "warning: " in ofOne, "$app\n$ofOne")
        val native =
            Build(b).run {
                compile(host)
                run(host, patched = false)
            }
        assertEquals(warns, native != build.run(build.host, patched = true), app)
    }

    /** The installed app makes one of the two where the update has no part in it. */
    private fun assertWarns(app: String, old: String, new: String) =
        assertEqual(app, old, new, warns = true)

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
            assertEqual(app, "\"b\"", "\"c\"")
            assertEqual(app, "\"a\"", "\"c\"")
            assertEqual(app, "return \"", "return \"x")
        }
    }

    /** Such a function type leaves out a default value, a `vararg` or the result. */
    @Test
    fun `a reference that is adapted to its type`() {
        for (on in
            listOf(
                "fun on() = 1",
                "fun on(n: Int = 1) {}",
                "fun on(vararg n: Int) {}",
                "fun on(n: Int = 1) = n",
            )) {
            val app =
                """
                fun reg(f: () -> Unit) { all.add(f) }
                fun removeListener(f: () -> Unit) { all.remove(f) }
                class Screen {
                    $on
                    fun start(): String { reg(this::on); return "a" }
                    fun stop(): String { removeListener(this::on); return "b" }
                }
                fun result() = Screen().run { start() + stop() + all.size }
                """
            assertEqual(app, "\"b\"", "\"c\"")
            assertEqual(app, "\"a\"", "\"c\"")
            assertEqual(app, "return \"", "return \"x")
        }
    }

    /** A native build does not find it either: each `Runnable` is another object. */
    @Test
    fun `an adapted reference as an object from Java`() {
        val app =
            """
            class Screen {
                fun on() = 1
                init { all.add(Runnable(this::on)) }
                fun stop(): String { all.remove(Runnable(this::on)); return "b" }
            }
            fun result() = Screen().run { stop() + all.size }
            """
        assertEqual(app, "\"b\"", "\"c\"")
    }

    /** It calls `save` with the default value, and `stop` looks for an equal one. */
    @Test
    fun `a default value behind an adapted reference as an object from Java`() {
        val app =
            """
            fun other() {}
            fun save(f: Any = ::other) = all.add(f)
            fun start(): String { Runnable(::save).run(); return "a" }
            fun stop(): String { all.remove(::other); return "b" }
            fun result() = start() + stop() + all.size
            """
        assertEqual(app, "\"b\"", "\"c\"")
    }

    /** What the constructor takes if the caller leaves it out is not what `remove` looks for. */
    @Test
    fun `a default value behind an adapted reference`() {
        fun app(mark: String) =
            """
            $BUS
            fun other() {}
            class Box(val f: Any = ::other)
            fun make(f: () -> Box): Any = f
            fun start(): String { all.add(::other); return "a" }
            fun stop(): String { all.remove(make(::Box)); return "$mark" }
            fun result() = start() + stop() + all.size
            """
        val build = Build(app("b"))
        build.compileHost()
        val report = build.compilePatch(app("c"))
        assertContains(report, "the reference to other is not equal")
        assertFalse("warning" in report, report)
    }

    /** Another module can make a reference to `HashSet.add` as well, so `start` has to stay. */
    @Test
    fun `an adapted reference to a function of a library`() {
        fun app(more: String) =
            """
            val names = HashSet<String>()
            class Screen {
                fun on() {}
                fun start(): String { all.add(this::on); listOf("a").forEach($more); return "a" }
                fun stop(): String { all.remove(this::on); return "b" }
            }
            fun result() = Screen().run { start() + stop() + all.size }
            """
        assertWarns(app("names::add"), "\"b\"", "\"c\"")
        assertEqual(app("{ names.add(it) }"), "\"b\"", "\"c\"")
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
        assertEqual(app(inline), "\"b\"", "\"c\"")
        assertEqual(app(inline), "return \"", "return \"x")
        val default =
            "fun reg(l: () -> Unit = ::on) { all.add(l) }\nfun unreg(l: () -> Unit = ::on) { all.remove(l) }"
        assertEqual(app(default, "all.remove(::on)"), "\"b\"", "\"c\"")
        assertEqual(app(inline), "{ all.add(::on) }", "{ all.size; all.add(::on) }")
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
        for (it in listOf(enum, parent)) assertWarns(it, "\"b\"", "\"c\"")
        val default = "val f: () -> Unit = ::on"
        assertEqual(app("class Q(val n: Int, $default)", "Q(1).f"), "\"b\"", "\"c\"")
        assertEqual(
            app("class Q(val n: Int, $default)\nfun make(m: (Int) -> Q) = m(1)", "make(::Q).f"),
            "\"b\"",
            "\"c\"",
        )
        // Java code and reflection can leave out all of them
        val reflected = "Class.forName(\"sample.Q\").getDeclaredConstructor().newInstance() as Q"
        assertWarns(app("class Q($default)", "($reflected).f"), "\"b\"", "\"c\"")
        assertEqual(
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
        assertEqual(field, field, both(field))
        assertEqual(field, more.first, more.second)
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
        assertEqual(app, app, new)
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
        assertFalse("warning: " in build.compilePatch(new, options = arrayOf(UNIVERSAL)))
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
                app("", "map.getOrPut(::on) { 1 }", "map.getOrPut(::on) { 2 }"),
                app("", "map.computeIfAbsent(::on) { 1 }", "map.computeIfAbsent(::on) { 2 }"),
                app(
                    "",
                    "map.merge(::on, 1) { a, b -> a + b }",
                    "map.merge(::on, 2) { a, b -> a + b }",
                ),
            )) assertEqual(it, "\"b\"", "\"c\"")
    }

    @Test
    fun `a function that comes along brings the next one`() {
        val app =
            """
            fun on() {}
            fun off() {}
            fun one(): String { all.remove(::on); return "b" }
            fun two(): String { all.add(::on); keys.add(::off); return "a" }
            fun three(): String { keys.remove(::off); return "c" }
            fun result() = two() + one() + three() + all.size + keys.size
            """
        assertEqual(app, "\"b\"", "\"d\"")
    }

    /** If one of them came along, the reference of the other module would be equal to none. */
    @Test
    fun `what another module can see stays`() {
        val (a, b) =
            versions(
                """
                // MODULE: core
                val all = ArrayList<Any>()
                fun on() {}
                fun leave() { all.remove(::on) }
                // MODULE: app(core)
                fun start(): String { all.add(::on); return "a" }
                fun stop(): String { all.remove(::on); return "<<b|c>>" }
                fun result(): String { start(); leave(); return "" + all.size + "<<x|y>>" }
                """
            )
        assertContains(assertUpdateMatchesNative(a, b), "warning: App.kt:")
    }

    /** The function with it has a second one, and that worked before. */
    @Test
    fun `a function whose other reference another module can see stays`() {
        val (a, b) =
            versions(
                """
                // MODULE: core
                val all = ArrayList<Any>()
                fun shared() {}
                fun leave() { all.remove(::shared) }
                // MODULE: app(core)
                fun on() {}
                fun start(more: Boolean): String { if (more) all.add(::on); all.add(::shared); return "a" }
                fun stop(): String { all.remove(::on); return "<<b|c>>" }
                fun result(): String { start(false); leave(); return "" + all.size + stop() + all.size }
                """
            )
        assertContains(assertUpdateMatchesNative(a, b), "warning: App.kt:")
    }

    /** The code of another module calls it with the default value of the installed app. */
    @Test
    fun `a default value that another module uses`() {
        for (code in
            listOf(
                """
                private fun on() {}
                fun reg(l: () -> Unit = ::on) { all.add(l) }
                fun stop(): String { all.remove(::on); return "<<b|c>>" + all.size }
                // MODULE: app(core)
                fun result(): String { reg(); return stop() }
                """,
                """
                class Bus {
                    private fun on() {}
                    fun reg(l: () -> Unit = this::on) { all.add(l) }
                    fun stop(): String { all.remove(this::on); return "<<b|c>>" + all.size }
                }
                // MODULE: app(core)
                fun result(): String = Bus().run { reg(); stop() }
                """,
            )) {
            val (a, b) = versions("// MODULE: core\nprivate val all = ArrayList<Any>()\n$code")
            val app = Modules(a)
            app.compileHost()
            assertContains(app.compileUpdate(b), "warning: Core.kt:")
        }
    }

    /** `close()` works, and only would not if it came along without the initializer. */
    @Test
    fun `nothing comes along if one of the others has to stay`() {
        val app =
            """
            class Screen {
                fun on() {}
                init { all.add(this::on) }
                fun close(): String { all.remove(this::on); return "x" }
                fun pause(): String { all.remove(this::on); return "b" }
            }
            fun result(): String { val s = Screen(); s.close(); return "" + all.size + "1" }
            """
        for (code in
            listOf(
                app,
                app.replace("init { all.add(this::on) }", "enum class E(val f: Any) { A(::top) }")
                    .replace("this::on", "::top")
                    .replace("val s = Screen()", "val s = Screen(); all.add(Screen.E.A.f)") +
                    "\nfun top() {}",
            )) {
            val build = Build("$BUS\n$code")
            build.compileHost(UNIVERSAL)
            val new = "$BUS\n${code.replace("\"b\"", "\"c\"")}"
            assertContains(build.compilePatch(new, options = arrayOf(UNIVERSAL)), "warning: ")
            assertEquals("01", build.run(build.host, patched = true))
        }
    }

    /** With a new class, functions with `x::class` run from the update, but no initializer does. */
    @Test
    fun `an initializer that stays although it asks for a class`() {
        val start =
            "$BUS\nsealed interface Event\nclass Open : Event\nopen class Page { fun title() = \"p\" }"
        for (code in
            listOf(
                """
                class Screen(e: Event) {
                    val name: String
                    fun on() {}
                    init { all.add(this::on); name = if (e::class == Open::class) "o" else "x" }
                    fun close(): String { all.remove(this::on); return name }
                }
                fun result() = Screen(Open()).close() + all.size
                """,
                """
                class Screen(e: Event) {
                    fun on() {}
                    val listener = this::on.also { all.add(it); all.add(e::class) }
                    fun close(): String { all.remove(this::on); return "d" }
                }
                fun result() = Screen(Open()).close() + all.size
                """,
                """
                annotation class Js
                interface Bridge { fun call(): String }
                class Web {
                    fun on() {}
                    fun attach(e: Event): Bridge {
                        all.add(this::on)
                        val name = if (e::class == Open::class) "o" else "x"
                        return object : Bridge { @Js override fun call() = name }
                    }
                    fun detach(): String { all.remove(this::on); return "d" }
                }
                fun result() = Web().run { attach(Open()).call() + detach() } + all.size
                """,
            )) {
            val page = "fun page() = <<Page()|Settings()>>.title() + <<1|2>>"
            val (a, b) =
                versions(
                    "$start\n<<|class Settings : Page()>>\n$page\n" +
                        code.replace("+ all.size", "+ all.size + page()")
                )
            val build = Build(a)
            build.compileHost(UNIVERSAL)
            assertFalse("warning: " in build.compilePatch(b, options = arrayOf(UNIVERSAL)), code)
            val native =
                Build(b).run {
                    compile(host)
                    run(host, patched = false)
                }
            assertEquals(native, build.run(build.host, patched = true), code)
        }
    }

    @Test
    fun `the other references of a function that comes along`() {
        val app =
            """
            class Bus {
                val l = LinkedHashMap<String, () -> Unit>()
                fun subscribe(k: String, f: () -> Unit) { l[k] = f }
                fun owns(k: String, f: () -> Unit) = l[k] == f
                fun unsubscribe(f: () -> Unit) { l.values.remove(f) }
            }
            class Screen(val bus: Bus) {
                fun onKey() {}
                fun onTouch() {}
                fun open() { bus.subscribe("key", this::onKey); bus.subscribe("touch", this::onTouch) }
                fun isActive() = bus.owns("touch", this::onTouch)
                fun close(): String { bus.unsubscribe(this::onKey); return "b" }
            }
            fun result() = Screen(Bus()).run { open(); "" + isActive() + close() + bus.l.keys }
            """
        assertEqual(app, "\"b\"", "\"c\"")
    }

    @Test
    fun `a function that a library module keeps for itself`() {
        val (a, b) =
            versions(
                """
                // MODULE: core
                private val all = ArrayList<Any>()
                private fun on() {}
                fun start(): String { all.add(::on); return "a" }
                fun stop(): String { all.remove(::on); return "<<b|c>>" + all.size }
                // MODULE: app(core)
                fun result() = start() + stop()
                """
            )
        assertFalse("warning: " in assertUpdateMatchesNative(a, b))
    }

    /** A caller that does not change expects the class that the installed app has. */
    @Test
    fun `an anonymous object without a type stays`() {
        val app =
            """
            class Screen {
                fun on() {}
                private fun start() = object { val n = 5; init { all.add(this@Screen::on) } }
                fun go(): Int = start().n
                fun stop(): String { all.remove(this::on); return "b" }
            }
            fun result() = Screen().run { "" + go() + stop() } + all.size
            """
        assertWarns(app, "\"b\"", "\"c\"")
        val annotated =
            """
            annotation class Get(val path: String)
            interface Api { fun load(): String }
            fun on() {}
            fun start(): Api { all.add(::on); return object : Api { @Get("x") override fun load() = "l" } }
            fun stop(): String { all.remove(::on); return "b" }
            fun result() = start().load() + stop() + all.size
            """
        assertWarns(annotated, "\"b\"", "\"c\"")
    }

    @Test
    fun `a function that a list only asks`() {
        val app =
            """
            class Item(val done: Boolean) { fun isBig() = done }
            val items = arrayListOf(Item(true), Item(false))
            fun one() = items.filter(Item::done).size
            fun two() = items.any(Item::isBig)
            fun stop(): String { items.removeAll(Item::done); return "b" + items.indexOfFirst(Item::isBig) }
            fun result() = "" + one() + two() + stop()
            """
        val build = Build("$BUS\n$app")
        build.compileHost()
        val report = build.compilePatch("$BUS\n${app.replace("\"b\"", "\"c\"")}")
        assertFalse("warning: " in report || "one()" in report, report)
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
        assertEqual(app, "\"b\"", "\"c\"")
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
        assertEqual(more(app), "\"b\"", "\"c\"")
        assertEqual(
            app,
            "val x: Int; init { x = 1 }",
            "val x: Int; val y: String; init { x = 1; y = \"\" }",
        )
    }

    @Test
    fun `the message names both places`() {
        val app =
            """
            class Box
            class Screen {
                fun on() {}
                init { all.add(this::on) }
                fun stop(): String { all.remove(this::on); return "b" }
            }
            fun result() = Screen().run { stop() + all.size }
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
