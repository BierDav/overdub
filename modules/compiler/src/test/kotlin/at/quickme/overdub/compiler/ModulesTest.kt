package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Updates of an app whose code is in several modules. */
class ModulesTest {
    @Test
    fun `the body of a function in another module`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            fun price() = 1
            // MODULE: app(core)
            fun result() = "price " + price()
            """,
            """
            // MODULE: core
            fun price() = 2
            // MODULE: app(core)
            fun result() = "price " + price()
            """,
        )
    }

    @Test
    fun `a changed function calls a new one of another module`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            fun price() = 1
            // MODULE: app(core)
            fun result() = "price " + price()
            """,
            """
            // MODULE: core
            fun price() = 1
            private val names = listOf("a", "b")
            fun names(sep: String) = names.joinToString(sep)
            // MODULE: app(core)
            fun result() = "price " + price() + names("-")
            """,
        )
    }

    @Test
    fun `a new class with subclasses in two modules`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            interface Shape { fun area(): Int }
            // MODULE: feature(core)
            fun shapes(): List<Shape> = emptyList()
            // MODULE: app(feature, core)
            fun result() = shapes().sumOf { it.area() }.toString()
            """,
            """
            // MODULE: core
            interface Shape { fun area(): Int }
            abstract class Named(val name: String, private val scale: Int = 2) : Shape {
                var asked = 0
                override fun toString(): String { asked++; return name + "*" + scale + ":" + area() + "#" + asked }
            }
            open class Square(val side: Int) : Named("square") { override fun area() = side * side }
            // MODULE: feature(core)
            class Room(side: Int, val height: Int) : Square(side) { override fun area() = super.area() * height }
            fun shapes(): List<Shape> = listOf(Square(2), Room(3, 4), object : Shape { override fun area() = 5 })
            // MODULE: app(feature, core)
            class Hall : Named("hall", 7) { override fun area() = asked * 100 }
            fun result(): String {
                val hall = Hall()
                return shapes().sumOf { it.area() }.toString() + shapes().take(2) + hall + hall
            }
            """,
        )
    }

    @Test
    fun `new fields and constructor parameters of a class in another module`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            data class User(val name: String)
            class Counter { var n = 0; fun up() = ++n }
            fun greet(u: User) = "hi " + u.name
            // MODULE: feature(core)
            fun users() = listOf(User("a"))
            // MODULE: app(feature, core)
            val counter = Counter()
            fun result() = users().map { greet(it) }.toString() + counter.up() + counter.up()
            """,
            """
            // MODULE: core
            data class User(val name: String, val age: Int = 7)
            class Counter(val step: Int = 1) { var n = 0; var asked = 10; fun up(): Int { asked++; n += step; return n } }
            fun greet(u: User) = "hi " + u.name + u.age
            // MODULE: feature(core)
            fun users() = listOf(User("a"), User("b", 3), User("c").copy(age = 9))
            // MODULE: app(feature, core)
            val counter = Counter(step = 5)
            fun result() = users().map { greet(it) }.toString() + counter.up() + counter.up() + counter.asked
            """,
        )
    }

    @Test
    fun `a new overridable member in another module`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            interface Screen { fun title(): String }
            open class Base { open fun id() = 1 }
            fun show(s: Screen, b: Base) = s.title() + b.id()
            // MODULE: feature(core)
            class Home : Base(), Screen { override fun title() = "home"; override fun id() = 2 }
            class Plain : Base(), Screen { override fun title() = "plain" }
            // MODULE: app(feature, core)
            class Own : Base(), Screen { override fun title() = "own" }
            fun result() = show(Home(), Home()) + show(Plain(), Plain()) + show(Own(), Own())
            """,
            """
            // MODULE: core
            interface Screen { fun title(): String; fun subtitle(n: Int): String = "none" + n }
            open class Base { open fun id() = 1; open val color: String get() = "red" }
            fun show(s: Screen, b: Base) = s.title() + b.id() + s.subtitle(3) + b.color
            // MODULE: feature(core)
            class Home : Base(), Screen { override fun title() = "home"; override fun id() = 2; override fun subtitle(n: Int) = "sub" + n }
            class Plain : Base(), Screen { override fun title() = "plain" }
            // MODULE: app(feature, core)
            class Own : Base(), Screen { override fun title() = "own"; override val color get() = "blue" + super.color }
            fun result() = show(Home(), Home()) + show(Plain(), Plain()) + show(Own(), Own())
            """,
        )
    }

    @Test
    fun `other result type of an abstract member in another module`() {
        val app =
            """
            // MODULE: feature(core)
            class Mine : Maker() { override fun make() = Word("mine") }
            fun other(): Maker = object : Maker() { override fun make() = Word("other") }
            // MODULE: app(feature, core)
            fun result() = use(Mine()) + use(other()) + use(object : Maker() { override fun make() = Word("app") })
            """
        fun core(type: String, use: String) =
            """
            // MODULE: core
            class Word(val text: String)
            abstract class Maker { abstract fun make(): $type }
            fun use(m: Maker) = $use"""
        assertUpdateMatchesNative(core("Any", "\"old\"") + app, core("Word", "m.make().text") + app)
    }

    @Test
    fun `inline functions, constants and default arguments of another module`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            const val LIMIT = 3
            inline fun twice(f: (Int) -> Int) = f(1) + f(2)
            fun label(text: String, end: String = "." + LIMIT) = text + end
            inline fun <reified T> isA(x: Any) = x is T
            // MODULE: app(core)
            fun limit() = LIMIT
            fun sum(): Int { var n = 0; twice { n += it; it }; return n + twice { it * 10 } }
            fun texts() = label("a") + label("b", "!")
            fun types() = "" + isA<String>("") + isA<Int>("")
            fun result() = "" + limit() + sum() + texts() + types()
            """,
            """
            // MODULE: core
            const val LIMIT = 4
            inline fun twice(f: (Int) -> Int) = f(1) + f(2) + f(3)
            fun label(text: String, end: String = "?" + LIMIT, more: Int = end.length) = text + end + more
            inline fun <reified T> isA(x: Any) = x is T
            // MODULE: app(core)
            fun limit() = LIMIT
            fun sum(): Int { var n = 0; twice { n += it; it }; return n + twice { it * 10 } }
            fun texts() = label("a") + label("b", "!")
            fun types() = "" + isA<String>("") + isA<Int>("") + isA<Int>(1)
            fun result() = "" + limit() + sum() + texts() + types()
            """,
        )
    }

    @Test
    fun `start values of properties and objects in another module`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            val greeting = "hello"
            var calls = 0
            object Config { val hosts = listOf("a"); fun first() = hosts.first() }
            fun touch() = ++calls
            // MODULE: app(core)
            val line = greeting + Config.first()
            fun result() = line + touch() + touch() + greeting + Config.hosts
            """,
            """
            // MODULE: core
            val greeting = "good day"
            val extra by lazy { greeting.length }
            var calls = 5
            object Config { val hosts = listOf("b", "c"); val port = 80; fun first() = hosts.first() + port }
            object New { val list = ArrayList<Int>(); init { list.add(Config.port) } }
            fun touch() = ++calls
            // MODULE: app(core)
            val line = greeting + Config.first()
            fun result() = line + touch() + touch() + greeting + Config.hosts + extra + New.list
            """,
        )
    }

    @Test
    fun `suspend functions, composables, value classes and generics across modules`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            @JvmInline value class Meters(val n: Int) { operator fun plus(o: Meters) = Meters(n + o.n) }
            class Box<T : Any>(val value: T) { fun <R : Any> map(f: (T) -> R) = Box(f(value)) }
            suspend fun load(m: Meters): Box<Meters> { delay(1); return Box(m + Meters(1)) }
            class Node { var text = "root"; val children = ArrayList<Node>(); fun dump(): String = text + children.map { it.dump() } }
            class NodeApplier(root: Node) : AbstractApplier<Node>(root) {
                override fun insertTopDown(index: Int, instance: Node) { current.children.add(index, instance) }
                override fun insertBottomUp(index: Int, instance: Node) {}
                override fun remove(index: Int, count: Int) { repeat(count) { current.children.removeAt(index) } }
                override fun move(from: Int, to: Int, count: Int) = error("not needed")
                override fun onClear() { root.children.clear() }
            }
            @Composable fun Text(value: String) { ComposeNode<Node, NodeApplier>(::Node) { set(value) { text = it } } }
            // MODULE: feature(core)
            @Composable fun Title(text: String, size: Int = 1) { Text(text + size) }
            // MODULE: app(feature, core)
            @Composable fun App() { Title("one") }
            fun result(): String = runBlocking {
                val root = Node()
                val recomposer = Recomposer(coroutineContext)
                val composition = Composition(NodeApplier(root), recomposer)
                composition.setContent { App() }
                val out = root.dump()
                composition.dispose()
                recomposer.cancel()
                out + load(Meters(3)).map { it.n.toString() }.value
            }
            """,
            """
            // MODULE: core
            @JvmInline value class Meters(val n: Int) { operator fun plus(o: Meters) = Meters(n + o.n); fun twice() = this + this }
            class Box<T : Any>(val value: T) { fun <R : Any> map(f: (T) -> R) = Box(f(value)); fun both() = listOf(value, value) }
            suspend fun load(m: Meters): Box<Meters> { delay(1); return Box(more(m)) }
            suspend fun more(m: Meters): Meters { yield(); return m.twice() + Meters(2) }
            class Node { var text = "root"; val children = ArrayList<Node>(); fun dump(): String = text + children.map { it.dump() } }
            class NodeApplier(root: Node) : AbstractApplier<Node>(root) {
                override fun insertTopDown(index: Int, instance: Node) { current.children.add(index, instance) }
                override fun insertBottomUp(index: Int, instance: Node) {}
                override fun remove(index: Int, count: Int) { repeat(count) { current.children.removeAt(index) } }
                override fun move(from: Int, to: Int, count: Int) = error("not needed")
                override fun onClear() { root.children.clear() }
            }
            @Composable fun Text(value: String) { ComposeNode<Node, NodeApplier>(::Node) { set(value) { text = it } } }
            // MODULE: feature(core)
            @Composable fun Title(text: String, size: Int = 2) { Text(text + size); Frame { Text("in") } }
            @Composable fun Frame(content: @Composable () -> Unit) { Text("<"); content(); Text(">") }
            // MODULE: app(feature, core)
            @Composable fun App() { Title("one"); Frame { Title("two", 5) } }
            fun result(): String = runBlocking {
                val root = Node()
                val recomposer = Recomposer(coroutineContext)
                val composition = Composition(NodeApplier(root), recomposer)
                composition.setContent { App() }
                val out = root.dump()
                composition.dispose()
                recomposer.cancel()
                out + load(Meters(3)).map { it.n.toString() }.value + load(Meters(1)).both() + more(Meters(9))
            }
            """,
        )
    }

    @Test
    fun `lambdas that suspend or return in inline functions of another module`() {
        val core =
            """
            // MODULE: core
            inline fun <T> safe(other: T, block: () -> T): T = try { block() } catch (e: IllegalStateException) { other }
            inline fun <T> timed(log: MutableList<String>, block: () -> T): T { log += "start"; try { return block() } finally { log += "end" } }
            inline fun <T> both(log: MutableList<String>, block: (Int) -> T) = timed(log) { listOf(block(1), safe(null) { block(2) }) }
            // MODULE: app(core)
            suspend fun load(n: Int): Int { delay(1); if (n > 5) error("too much"); return n }
            """
        assertUpdateMatchesNative(
            """
            $core
            fun result() = runBlocking { "" + load(1) }
            """,
            """
            $core
            inline fun <T> own(log: MutableList<String>, block: (Int) -> T) = both(log) { block(it + 1) } + both(log, block)
            suspend fun early(log: MutableList<String>): Int {
                for (i in 1..3) timed(log) { load(1); if (i == 2) return load(5) }
                return 0
            }
            fun plain(log: MutableList<String>): Int { both(log) { if (it == 2) return 7 }; return 0 }
            fun result() = runBlocking {
                val log = ArrayList<String>()
                "" + safe(9) { load(1) } + safe(9) { load(6) } + safe(9) { 3 } +
                    both(log) { load(it * 5) } + both(log) { load(it * 3) } + own(log) { load(it) } +
                    early(log) + plain(log) + log
            }
            """,
        )
    }

    /** The version for lambdas that suspend cannot call an ordinary function value. */
    @Test
    fun `a function value next to a lambda that suspends`() {
        val app = { call: String ->
            """
            // MODULE: core
            inline fun join(a: () -> String, b: () -> String = { "B" }) = a() + b()
            // MODULE: app(core)
            suspend fun first(): String { yield(); return "A" }
            fun second() = "S"
            val stored = { "V" }
            fun result() = runBlocking { $call }
            """
        }
        val old = app("\"old\"")
        for (other in
            listOf(
                "join({ first() }, ::second)",
                "join({ first() }, stored)",
                "join({ first() })",
            )) {
            val message = refusal(old, app(other))
            assertContains(message, "App.kt:")
            assertContains(
                message,
                "join is in another module and gets a lambda that suspends. Then 'b'",
            )
        }
        for (other in
            listOf(
                "join({ first() }, { second() })",
                "join({ \"A\" }, ::second)",
                "join({ \"A\" })",
            )) {
            assertUpdateMatchesNative(old, app(other))
        }
    }

    /** The caller does not change, and nobody sees there what takes the entry out of the list. */
    @Test
    fun `an enum with a new entry in inline functions and default values of another module`() {
        fun app(entries: String) =
            """
            // MODULE: core
            enum class Mode { $entries }
            inline fun List<Mode>.firstText() = first().toString()
            fun title(l: List<Mode>, s: String = l.first().toString()) = s + l.size
            // MODULE: app(core)
            fun show(l: List<Mode>) = l.firstText()
            fun showTitle(l: List<Mode>) = title(l)
            fun result() = show(Mode.entries) + showTitle(Mode.entries)
            """
        assertUpdateMatchesNative(app("A, B"), app("A, B, C"))
    }

    @Test
    fun `an array of an enum with a new entry in another module`() {
        fun app(entries: String) =
            """
            // MODULE: core
            enum class Mode { $entries }
            class Page(val all: Array<Mode>)
            fun count(all: Array<Mode>) = all.size
            // MODULE: app(core)
            class Pages(val all: Array<Mode>, val pages: Array<Page>)
            fun show(p: Pages) = "" + p.all.size + p.pages[0].all.size + count(p.all)
            fun result() = show(Pages(Mode.values(), arrayOf(Page(arrayOf(Mode.A)))))
            """
        assertUpdateMatchesNative(app("A, B"), app("A, B, C"))
    }

    @Test
    fun `an array of a new class as one of its interface in another module`() {
        fun app(line: String, make: String) =
            """
            // MODULE: core
            interface Shape { fun area(): Int }
            class Square(val a: Int) : Shape { override fun area() = a * a }
            class Box<T>(val x: T) { fun raw(): Any? = x }
            fun open(x: Any?) = (x as Array<Shape>).sumOf { it.area() }
            // MODULE: app(core)
            $line
            fun own(x: Any?) = (x as Array<Shape>).size
            fun result() = "" + open($make) + open(Box($make).raw()) + own(Box($make).raw())
            """
        val line = "class Line(val a: Int) : Shape { override fun area() = a * 3 }"
        for (isUniversal in listOf(false, true)) assertUpdateMatchesNative(
            app("", "arrayOf(Square(2))"),
            app(line, "arrayOf(Line(2))"),
            isUniversal,
        )
    }

    @Test
    fun `an array of a local class in code that does not change`() {
        fun app(end: String) =
            """
            // MODULE: core
            interface Shape { fun area(): Int }
            fun sum(all: Array<out Shape>) = all.sumOf { it.area() }
            fun three(): Int { val o = object : Shape { override fun area() = 3 }; return sum(arrayOf(o)) }
            // MODULE: app(core)
            fun two(): Int {
                class Dot : Shape { override fun area() = 1 }
                return sum(arrayOf(Dot(), Dot()))
            }
            fun result() = "" + two() + three() + "$end"
            """
        for (isUniversal in listOf(false, true)) assertUpdateMatchesNative(
            app("old"),
            app("new"),
            isUniversal,
        )
    }

    /** Each module of the update has its own class for the listeners that it makes. */
    @Test
    fun `a listener that two modules make is equal`() {
        val a =
            """
            // MODULE: core
            object Bus { val all = ArrayList<Any>() }
            class Screen { fun on() {} }
            // MODULE: feature(core)
            fun add(s: Screen, n: Long) = n
            // MODULE: app(core, feature)
            fun remove(s: Screen, d: Double) = d
            fun result(): String {
                val s = Screen()
                return "${'$'}{add(s, 7)} ${'$'}{remove(s, 2.5)} left ${'$'}{Bus.all.size}"
            }
            """
        val listener = "fun interface Listener { fun on() }"
        val other = "fun interface Other { fun on() }"
        assertUpdateMatchesNative(
            a,
            a.replace("class Screen", "$listener\n$other\nclass Screen")
                .replace(
                    "n: Long) = n",
                    "n: Long): Long { val x = n * 31; Bus.all.add(Listener(s::on)); Bus.all.add(Other(s::on)); return x }",
                )
                .replace(
                    "d: Double) = d",
                    "d: Double): Double { val x = d / 3; Bus.all.remove(Listener(s::on)); return x }",
                ),
        )
    }

    @Test
    fun `a removed function and changes in all modules at once`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            fun old() = "old"
            internal fun helper() = "core helper"
            fun core() = helper() + old()
            // MODULE: feature(core)
            internal fun helper() = "feature helper"
            fun feature() = helper() + old()
            // MODULE: app(feature, core)
            internal fun helper() = "app helper"
            fun result() = helper() + feature() + core()
            """,
            """
            // MODULE: core
            internal fun helper() = "new core helper"
            fun core() = helper()
            // MODULE: feature(core)
            internal fun helper() = "new feature helper"
            fun feature() = helper()
            // MODULE: app(feature, core)
            internal fun helper() = "new app helper"
            fun result() = helper() + feature() + core()
            """,
        )
    }

    @Test
    fun `a changed constructor that unchanged code of another module calls`() {
        val a =
            """
            // MODULE: core
            open class Price(val cents: Int)
            class Tax(net: Int) : Price(net * 2) { constructor() : this(5) }
            // MODULE: ui(core)
            enum class Kind(val tax: Tax) { A(Tax()), B(Tax(2)) }
            open class Holder(val tax: Tax)
            object One : Holder(Tax(3))
            class Row : Holder { constructor() : super(Tax()); constructor(k: Int) : super(Tax(k)) }
            // MODULE: app(ui, core)
            fun result() =
                listOf(Tax(), Kind.A.tax, Kind.B.tax, One.tax, Row().tax, Row(9).tax).map { it.cents }
                    .toString()
            """
        assertUpdateMatchesNative(a, a.replace("net * 2", "net * 3"))
    }

    @Test
    fun `code without a change does not need what the installed app lacks`() {
        val a =
            """
            // MODULE: app
            class Order
            fun size(x: Any) = (x as? Array<Order>)?.size
            fun name() = Array<Order>::class.java.simpleName
            fun cast(x: Any) = (x as Array<Order>).size
            fun word() = "old"
            fun result() = word() + size(1) + name() + cast(arrayOf(Order()))
            """
        val report = assertUpdateMatchesNative(a, a.replace("old", "new"))
        for (name in listOf("size", "name", "cast")) assertFalse("sample/$name(" in report, report)
    }

    /**
     * The installed app may not be able to make such an array, above all one of an older version.
     */
    @Test
    fun `calls without values for a vararg stay as they are if they do not change`() {
        fun version(word: String) =
            """
            // MODULE: app
            interface Shape
            class Square : Shape
            fun <T> many(vararg all: T): Any = all
            fun <T : Shape> shapes(vararg all: T): Any = all
            fun name(a: Any) = a.javaClass.simpleName
            fun direct() = name(many<Int>()) + name(many<List<Int>>()) + name(shapes<Square>())
            fun nested() = name(many<Array<Int>>()) + name(many<Array<Array<Square>>>())
            fun loop(): String {
                var s = ""
                for (i in 1..2) { val a = many<List<Int>>(); s += name(a) + name(many<Int>()) }
                return s
            }
            suspend fun waits(): String {
                val a = many<List<Int>>()
                kotlinx.coroutines.yield()
                return name(a) + name(many<Array<Int>>())
            }
            fun changed() = "$word"
            fun result() =
                direct() + nested() + loop() + kotlinx.coroutines.runBlocking { waits() } + changed()
            """
        val report = assertUpdateMatchesNative(version("old"), version("new"))
        assertContains(report, "functions in patch 1,")
    }

    /** Which array the update would make there depends on the app and on the rest of the module. */
    @Test
    fun `an array of a class inside of a function stays as it is if nothing changes there`() {
        fun version(body: String) =
            """
            // MODULE: app
            interface Shape { fun area() = 2 }
            interface Named
            fun total(all: Array<out Shape>) = all.sumOf { it.area() }
            fun both(): Int {
                class Both : Shape, Named
                val all = arrayOf(Both(), Both())
                return total(all)
            }
            fun nested(): String {
                class Both : Named, Shape
                var s = ""
                for (i in 1..2) s += arrayOf(arrayOf(Both())).size
                return s + arrayOf(object : Shape {}).javaClass.componentType.isInterface
            }
            fun names(): Int { $body }
            fun result() = both().toString() + nested() + names()
            """
        val other = "val all: Array<out Named>? = null; return if (all == null) 1 else 2"
        val report = assertUpdateMatchesNative(version("return 0"), version(other))
        assertContains(report, "functions in patch 1,")
    }

    @Test
    fun `a module without the plugin in between`() {
        val a =
            """
            // MODULE: core
            fun price() = 1
            // PLAIN: ui(core)
            fun ui() = "ui " + price()
            // MODULE: app(ui, core)
            fun result() = ui() + price()
            """
        assertUpdateMatchesNative(a, a.replace("price() = 1", "price() = 2"))
        // the compiled code of `ui` has the old value in it
        val b = a.replace("fun price() = 1", "fun price(tax: Int = 1) = tax")
        val message = refusal(b, b.replace("tax: Int = 1", "tax: Int = 3"))
        assertContains(message, "the module 'core' changed the default value")
        assertContains(message, "'ui' uses this module without the plugin")
    }

    @Test
    fun `the folder of the source does not change the ID of a build`() {
        val source =
            """
            // MODULE: core
            private val names = listOf("a", "b")
            open class Screen(val title: String = "none") { open fun show() = title + names }
            inline fun <T> twice(f: () -> T) = listOf(f(), f())
            // FILE: a/Zebra.kt
            private val stripes = names().size
            fun zebra(vararg n: Int) = "zebra" + stripes + n.size
            // FILE: b/Ape.kt
            fun names() = listOf("ape")
            fun fails(): Nothing = error("no")
            // MODULE: app(core)
            private class Home : Screen("home") { override fun show() = super.show() + 1 }
            val start = twice { Home().show() }
            fun result() = start.toString() + zebra(1, 2)
            """
        // a generated file can be before or behind the others, depending on where its folder is
        val (here, there) =
            listOf(source, source.replace("FILE: a/", "FILE: z/")).map {
                Modules(it).apply { compileHost() }.manifests()
            }
        assertEquals(here, there)
    }
}
