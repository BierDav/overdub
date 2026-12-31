package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** Changes of a class that must not replace it, so that everything else can stay native. */
class ExtendedClassTest {
    private fun assertExtends(a: String, b: String, vararg classes: String): String {
        val report = assertPatchMatchesNative(a, b, Build.DEFAULTS)
        assertContains(report, "replaced classes 0")
        for (c in classes) assertContains(report, "extended class $c")
        return report
    }

    @Test
    fun `new constructor parameter of a data class`() {
        val shared =
            """
            fun title(s: Song) = s.name + "/" + s.seconds
            fun titles(l: List<Song>) = l.map { title(it) }.toString()
            """
        val a =
            """
            data class Song(val name: String, val seconds: Int = 60)
            $shared
            fun result(): String {
                val s = Song("one")
                val t = s.copy(seconds = 90)
                return titles(listOf(s, t)) + s + (s == t) + (s.hashCode() == Song("one").hashCode())
            }
            """
        val b =
            """
            data class Song(val name: String, val seconds: Int = 60, val liked: Boolean = false, val tags: List<String> = listOf(name), val plays: Long = seconds * 2L)
            $shared
            fun result(): String {
                val s = Song("one")
                val t = s.copy(seconds = 90, liked = true)
                val (name, seconds, liked, tags) = t
                return titles(listOf(s, t)) + s + t + (s == t) + (s == Song("one")) + (s.hashCode() == Song("one").hashCode()) + name + seconds + liked + tags + t.plays
            }
            """
        val report = assertExtends(a, b, "Song +liked +tags +plays")
        assertFalse("~ sample/title(" in report, "reads only fields that did not change:\n$report")
    }

    @Test
    fun `a field gets or loses its start value`() {
        fun app(field: String, block: String) =
            """
            var calls = 0
            fun next() = ++calls
            class Counter { $field; init { $block } }
            fun result(): String = "" + Counter().id + calls
            """
        val own = app("var id = next()", "id += 0")
        val block = app("var id: Int", "id = 7")
        assertExtends(own, block, "Counter")
        assertExtends(block, own, "Counter")
    }

    @Test
    fun `new fields that start with nothing`() {
        val a =
            """
            class Song(val name: String)
            fun next(a: UInt, b: ULong) = "${'$'}{a.inc()} ${'$'}b" // the app knows unsigned numbers
            fun result(): String = Song("one").name + next(1u, 2uL)
            """
        val b =
            """
            class Song(val name: String) {
                var plays: UInt = 0u
                var bytes: ULong = 0uL
                var stars = 0
                var liked = false
                var note: String? = null
            }
            fun result(): String {
                val s = Song("one")
                val before = listOf<Any?>(s.plays, s.bytes, s.stars, s.liked, s.note)
                s.plays++
                return s.name + before + s.plays + next(1u, 2uL)
            }
            fun next(a: UInt, b: ULong) = "${'$'}{a.inc()} ${'$'}b"
            """
        assertExtends(a, b, "Song +plays +bytes +stars +liked +note")
    }

    @Test
    fun `new property and init block with the same constructor`() {
        val shared =
            """
            fun make(n: Int) = Counter(n)
            fun show(c: Counter) = c.start.toString()
            """
        val a =
            """
            class Counter(val start: Int) { var now = start; fun next() = ++now }
            $shared
            fun result(): String { val c = make(3); c.next(); return show(c) + c.now }
            """
        val b =
            """
            class Counter(val start: Int) {
                var now = start
                private val steps = ArrayList<Int>()
                var last: Int
                lateinit var name: String
                val half by lazy { start / 2.0 }
                init { steps.add(start); last = -start }
                fun next(): Int { last = now; steps.add(++now); if (!::name.isInitialized) name = "n" + now; return now }
                override fun hashCode() = 7
                fun all() = "${'$'}steps ${'$'}last ${'$'}name ${'$'}half"
            }
            $shared
            fun result(): String { val c = make(3); c.next(); c.next(); c.last += 10; return show(c) + c.now + c.all() }
            """
        // an override is new, so the class gets replaced; without it the class is extended
        val report = assertExtends(a, b.replace("override fun hashCode() = 7", ""), "Counter")
        assertFalse("~ sample/make(" in report, "the constructor is the same:\n$report")
        assertContains(assertPatchMatchesNative(a, b, Build.DEFAULTS), "replaced class Counter")
    }

    @Test
    fun `base classes, library base classes and secondary constructors`() {
        val a =
            """
            abstract class Base(val id: Int) { val twice = id * 2; open fun text() = "b" + id }
            class Child(id: Int) : Base(id + 1) { override fun text() = "c" + super.text() + twice }
            class Failed(val code: Int) : Exception("code " + code)
            class Range { val from: Int; val to: Int; constructor(from: Int, to: Int) { this.from = from; this.to = to }; constructor(to: Int) : this(0, to) }
            fun child() = Child(4)
            fun result(): String {
                val m = try { throw Failed(4) } catch (e: Failed) { "" + e.message + e.code }
                return child().text() + m + Range(5).to
            }
            """
        val b =
            """
            abstract class Base(val id: Int) { val twice = id * 2; val thrice = twice + id; open fun text() = "b" + id + thrice }
            class Child(id: Int) : Base(id + 1) { private val own = thrice + 1; override fun text() = "c" + super.text() + twice + own }
            class Failed(val code: Int, val hint: String = "h" + code, cause: Throwable? = null) : Exception("code " + code + hint, cause)
            class Range { val from: Int; val to: Int; val step: Int; constructor(from: Int, to: Int, step: Int) { this.from = from; this.to = to; this.step = step }; constructor(to: Int) : this(0, to, 2) }
            fun child() = Child(4)
            fun result(): String {
                val m = try { throw Failed(4) } catch (e: Failed) { "" + e.message + e.code + e.hint }
                return child().text() + m + Range(5).to + Range(5).step + Range(1, 2, 3).step
            }
            """
        assertExtends(a, b, "Base +thrice", "Child +own", "Failed +hint", "Range +step")
    }

    @Test
    fun `lambdas and objects in the start values of a class with default arguments`() {
        val a =
            """
            interface Listener { fun on(i: Int): String }
            class Model(val scale: Int = 2, val log: (String) -> Unit = { println(it) }) {
                private val items = ArrayList<Int>()
                val add: (Int) -> Int = { items.add(it * scale); items.size }
                val listener: Listener = object : Listener { override fun on(i: Int) = "on" + i + items }
            }
            fun model(l: ArrayList<String>) = Model { l.add(it) }
            fun result(): String { val l = ArrayList<String>(); val m = model(l); m.add(1); m.log("x"); return m.listener.on(1) + l + Model().scale }
            """
        val b =
            """
            interface Listener { fun on(i: Int): String }
            class Model(val scale: Int = 2, val log: (String) -> Unit = { println(it) }) {
                private val items = ArrayList<Int>()
                private var count = 0
                val add: (Int) -> Int = { count++; items.add(it * scale); items.size }
                val listener: Listener = object : Listener { override fun on(i: Int) = "on" + i + items + this@Model.count }
                val all = buildList { add(scale); addAll(items); add(count) }
            }
            fun model(l: ArrayList<String>) = Model { l.add(it) }
            fun result(): String { val l = ArrayList<String>(); val m = model(l); m.add(1); m.log("x"); return m.listener.on(1) + l + Model().scale + m.all }
            """
        val report = assertExtends(a, b, "Model +count +all")
        assertFalse("~ sample/model(" in report, "the constructor is the same:\n$report")
    }

    @Test
    fun `other type, removed field and other start value`() {
        val a =
            """
            class Box(val size: Int, val old: String) { var level = 1; val kept = "k" }
            fun kept(b: Box) = b.kept + b.level
            fun box() = Box(1, "x")
            fun result(): String = kept(box()) + box().size + box().old
            """
        val b =
            """
            class Box(val size: Long) { var level = 5; val kept = "k" }
            fun kept(b: Box) = b.kept + b.level
            fun box() = Box(10_000_000_000)
            fun result(): String { val b = box(); b.level++; return kept(b) + b.size }
            """
        val report = assertExtends(a, b, "Box +size")
        // The plugin of the release cannot say how the function would look with the old class.
        if (!Compiler.hasOtherPlugin)
            assertFalse("~ sample/kept(" in report, "only a start value changed:\n$report")
    }

    @Test
    fun `property gets its own getter or loses it`() {
        val a =
            """
            class Volume { var level = 1; var name: String = "a"; get() = field + "!" }
            var top = 1
            var other: Int = 1
                get() = field * 100
            fun result(): String { val v = Volume(); v.level = 20; top = 20; other++; return "" + v.level + v.name + top + other }
            """
        val b =
            """
            class Volume { var level = 1; set(value) { field = minOf(value, 10); changes++ }; var changes = 0; var name: String = "a" }
            var top = 1
                set(value) { field = minOf(value, 10) }
            var other: Int = 1
            fun result(): String { val v = Volume(); v.level = 20; top = 20; other++; return "" + v.level + v.changes + v.name + top + other }
            """
        assertExtends(a, b, "Volume +changes")
    }

    @Test
    fun `generic class, inner class and a class that holds the changed one`() {
        val a =
            """
            class Page<T : Any>(val items: List<T>) { inner class Cursor { var at = 0; fun next() = items[at++] } }
            class Holder(val page: Page<String>) { val first = page.items.first() }
            fun result(): String { val h = Holder(Page(listOf("a", "b"))); return h.first + h.page.Cursor().next() }
            """
        val b =
            """
            class Page<T : Any>(val items: List<T>, val more: T? = null) { inner class Cursor { var at = 0; val size = items.size; fun next() = items[at++] } }
            class Holder(val page: Page<String>) { val first = page.items.first() }
            fun result(): String { val h = Holder(Page(listOf("a", "b"), "c")); val c = h.page.Cursor(); return h.first + c.next() + c.size + h.page.more }
            """
        val report = assertExtends(a, b, "Page +more", "Cursor +size")
        assertFalse("class Holder" in report, report)
    }

    @Test
    fun `state class of a screen`() {
        val a =
            composeApp(
                """
                data class UiState(val count: Int = 0)
                class Model { val state = mutableStateOf(UiState()); fun up() { state.value = state.value.copy(count = Store.count) } }
                val model = Model()
                @Composable fun Label(s: UiState) { Text("count " + s.count) }
                @Composable fun App() { val c = Store.count; SideEffect { if (c != model.state.value.count) model.up() }; Label(model.state.value) }
                """
            )
        val b =
            composeApp(
                """
                data class UiState(val count: Int = 0, val hint: String? = null)
                class Model { val state = mutableStateOf(UiState()); val ups = mutableStateOf(0); fun up() { ups.value++; state.value = state.value.copy(count = Store.count, hint = "up " + ups.value) } }
                val model = Model()
                @Composable fun Label(s: UiState) { Text("count " + s.count); s.hint?.let { Text(it) } }
                @Composable fun App() { val c = Store.count; SideEffect { if (c != model.state.value.count) model.up() }; Label(model.state.value) }
                """
            )
        assertExtends(a, b, "UiState +hint", "Model +ups")
    }

    @Test
    fun `interface function with other parameters`() {
        val shared =
            """
            class Screen(val p: Platform) { fun title() = p.name + "!" }
            fun screen(p: Platform) = Screen(p)
            fun inside(): Platform = object : Platform { override val name = "inside" }
            """
        val a =
            """
            interface Platform { val name: String; fun open(done: () -> String): String = "default " + done(); fun old() = "old" }
            class Phone : Platform { override val name = "phone"; override fun open(done: () -> String) = "phone " + done() }
            object Desk : Platform { override val name = "desk" }
            $shared
            fun result(): String = listOf(Phone(), Desk, inside()).map { screen(it).title() + it.open { "x" } + it.old() }.toString()
            """
        val b =
            """
            interface Platform { val name: String; val size: Int get() = name.length; fun open(done: (Int) -> String): String = "default " + done(size); suspend fun load(): Int { delay(1); return 1 } }
            class Phone : Platform { override val name = "phone"; override val size = 7; override fun open(done: (Int) -> String) = "phone " + done(1) + super.open(done); override suspend fun load(): Int = super.load() + 10 }
            object Desk : Platform { override val name = "desk"; override fun open(done: (Int) -> String) = "desk " + done(2) }
            class New : Platform by Desk { override val size = 3 }
            $shared
            fun result(): String {
                val here = object : Platform { override val name = "here"; override suspend fun load() = 5 }
                return listOf(Phone(), Desk, inside(), New(), here).map { p -> screen(p).title() + p.open { "x" + it } + p.size + runBlocking { p.load() } }.toString()
            }
            """
        val report = assertExtends(a, b, "Phone")
        assertFalse("~ sample/screen(" in report, "it did not change:\n$report")
    }

    @Test
    fun `new members of a base class`() {
        val a =
            """
            abstract class Shape(val n: Int) { abstract fun area(): Int; open fun text() = "shape" + area() }
            open class Box(n: Int) : Shape(n) { override fun area() = n * n }
            class Big(n: Int) : Box(n + 1)
            fun shapes(): List<Shape> = listOf(Box(2), Big(2))
            fun result(): String = shapes().map { it.text() }.toString()
            """
        val b =
            """
            abstract class Shape(val n: Int) { abstract fun area(): Int; open fun text() = "shape" + area() + edge(1) + color; protected open fun edge(by: Int): Long = n.toLong() * by; abstract val color: String }
            open class Box(n: Int) : Shape(n) { override fun area() = n * n; override fun edge(by: Int) = super.edge(by) + 4; override val color get() = "red" }
            class Big(n: Int) : Box(n + 1) { override fun edge(by: Int) = super.edge(by) * 100; override val color = "blue" }
            fun shapes(): List<Shape> = listOf(Box(2), Big(2))
            fun result(): String = shapes().map { it.text() }.toString()
            """
        val report = assertExtends(a, b, "Big")
        assertFalse("~ sample/shapes(" in report, "it did not change:\n$report")
    }

    @Test
    fun `new member that an old function implements`() {
        val a =
            """
            interface Named { val name: String }
            open class Base { fun label() = "base" }
            class Item(override val name: String) : Base(), Named
            fun result(): String = Item("a").let { it.name + it.label() }
            """
        val b =
            """
            interface Named { val name: String; fun label(): String }
            open class Base { fun label() = "base" }
            class Item(override val name: String) : Base(), Named
            fun result(): String { val n: Named = Item("a"); return n.name + n.label() + 2 }
            """
        assertExtends(a, b)
        val late = "\nclass Late : Base(), Named { override val name = \"late\" }"
        assertExtends(a, b.replace("n.label() + 2", "n.label() + Late().label()") + late)
        // a class with a library base class, which is known to the app build
        fun other(body: String) =
            "\nclass Other(override val name: String) : java.util.ArrayList<Int>(), Named { $body }"
        assertExtends(
            a + other(""),
            b.replace("n.label() + 2", "n.label() + Other(\"o\").label()") +
                other("override fun label() = \"other\" + size"),
        )
    }

    /** `override fun make() = Word(…)` stays as it is, but overrides another member now. */
    @Test
    fun `other result type of an abstract member`() {
        fun app(type: String, use: String) =
            """
            class Word(val text: String)
            abstract class Maker { abstract fun make(): $type }
            interface Holder { val word: $type }
            fun use(m: Maker) = $use
            fun use(h: Holder) = ${use.replace("m.make()", "h.word")}

            open class Mine : Maker() { override fun make() = Word("mine") }
            class Sub : Mine() { override fun make() = Word("sub") }
            object Single : Maker() { override fun make() = Word("object") }
            enum class Entry : Holder { ONE { override val word = Word("entry") } }
            class Given(override val word: Word) : Holder
            class Passed(h: Given) : Holder by h
            val kept: Maker = object : Maker() { override fun make() = Word("kept") }
            fun local(): Maker { class Local : Maker() { override fun make() = Word("local") }; return Local() }
            fun result() = use(Mine()) + use(Sub()) + use(Single) + use(Entry.ONE) + use(Given(Word("given"))) +
                use(Passed(Given(Word("by")))) + use(kept) + use(local()) +
                use(object : Holder { override val word = Word("anonymous") }) +
                listOf(1).map { object : Maker() { override fun make() = Word("lambda" + it) } }.map { use(it) }
            """
        assertExtends(app("Any", "\"old \""), app("Word", "m.make().text + \" \""))
    }

    @Test
    fun `changed class inside of a replaced object`() {
        fun app(init: String, text: String) =
            """
            object Manager {
                $init
                private data class Pending(val name: String, val time: Long) {
                    fun text() = "$text" + name
                }
                class Open(val number: Int) { fun text() = "$text" + number }
                private val pending = Pending("a", 1)
                fun result() = pending.text() + pending + pending.copy(time = 2) + Open(3).text()
            }
            fun result(): String = Manager.result() + Manager.Open(4).text()
            """
        val report =
            assertPatchMatchesNative(
                app("", "old"),
                app("val log = ArrayList<String>()\ninit { log.add(\"started\") }", "new"),
            )
        assertContains(report, "replaced classes 1")
    }
}
