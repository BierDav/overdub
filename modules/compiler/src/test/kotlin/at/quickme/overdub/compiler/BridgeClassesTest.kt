package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Classes of an update below a native class that several modules have a bridge class for. */
class BridgeClassesTest {
    /** Each module has a class of its own for a library class that new classes extend. */
    private fun assertSuperReaches(core: String, app: String, result: String) {
        val (a, b) =
            versions(
                """
                // MODULE: core
                $core
                // MODULE: app(core)
                $app
                fun result() = "$result"
                """
            )
        assertUpdateMatchesNative(a, b)
    }

    @Test
    fun `super calls with another constructor of the base class than in another module`() {
        assertSuperReaches(
            """
            open class First : Exception("a") { override fun toString() = "1" + super.toString().takeLast(3) }
            """,
            """
            open class Second(<<|val more: Int = 1>>) : Exception("b", null) {
                override fun toString() = "2" + super.toString().takeLast(3) + <<1|2>>
            }
            class Below(<<|val less: Int = 1>>) : Second() { override fun toString() = "3" + super.toString() }
            """,
            "\${First()} \${Second()} \${Below()}",
        )
    }

    @Test
    fun `a protected function with another constructor of the base class than in another module`() {
        assertSuperReaches(
            """
            open class Dice : java.util.Random() { override fun next(bits: Int) = (super.next(bits) and 0) + 1 }
            """,
            """
            open class Fixed(<<|val more: Int = 1>>) : java.util.Random(5) {
                override fun next(bits: Int) = super.next(bits) % 10 + <<1|20>>
            }
            """,
            "\${Dice().nextInt()} \${Fixed().nextInt()}",
        )
    }

    @Test
    fun `a protected field with another constructor of the base class than in another module`() {
        assertSuperReaches(
            """
            open class Bytes : java.io.ByteArrayOutputStream() { fun written() = count }
            """,
            """
            open class Ones(<<|val more: Int = 1>>) : java.io.ByteArrayOutputStream(9) {
                fun written(): Int { write(1); return count + <<1|2>> }
            }
            """,
            "\${Bytes().written()} \${Ones().written()}",
        )
    }

    @Test
    fun `super calls in two modules that do not know each other`() {
        val (a, b) =
            versions(
                """
                // MODULE: one
                open class First(<<|val more: Int = 1>>) : Exception("a") {
                    override fun toString() = "1" + super.toString().takeLast(3) + <<1|2>>
                }
                // MODULE: two
                open class Second(<<|val more: Int = 1>>) : Exception("b", null) {
                    override fun toString() = "2" + super.toString().takeLast(3) + <<1|2>>
                }
                // MODULE: app(one, two)
                class Third(<<|val less: Int = 1>>) : Second() { override fun toString() = "3" + super.toString() }
                fun result() = "${'$'}{First()} ${'$'}{Second()} ${'$'}{Third()}"
                """
            )
        assertUpdateMatchesNative(a, b)
    }

    @Test
    fun `a super call that only the class of another module can do is refused`() {
        val (a, b) =
            versions(
                """
                // MODULE: core
                open class Names : ArrayList<String>() { override fun add(element: String) = super.add(element + "!") }
                fun names() = Names().apply { add("a") }
                // MODULE: app(core)
                open class Few : ArrayList<String>(3) { override fun clear() { super.clear() } }
                class More(<<|val more: Int = 1>>) : ArrayList<String>(3) {
                    <<|override fun add(element: String) = super.add(element + "?")>>
                }
                fun result() = "${'$'}{names()} ${'$'}{More().apply { add("c") }}"
                """
            )
        val message = refusal(a, b)
        assertContains(message, "App.kt:")
        assertContains(message, "only in different modules")
    }

    @Test
    fun `two objects in one function whose base classes are ready in different modules`() {
        val (a, b) =
            versions(
                """
                // PLAIN: web
                open class PageClient { open fun finished(url: String) = "page " + url }
                open class ChromeClient { open fun title(text: String) = "title " + text }
                fun open(p: PageClient, c: ChromeClient) = p.finished("u") + c.title("t")
                // MODULE: core(web)
                fun help(): PageClient = object : PageClient() {
                    override fun finished(url: String) = super.finished(url) + "help"
                }
                // MODULE: app(web, core)
                fun result(): String = help().finished("h") + open(
                    object : PageClient() { override fun finished(url: String) = super.finished(url) + "<<1|2>>" },
                    object : ChromeClient() { override fun title(text: String) = super.title(text) + "!" },
                )
                """
            )
        assertUpdateMatchesNative(a, b)
    }

    @Test
    fun `classes with the same interface in two modules`() {
        val (a, b) =
            versions(
                """
                // MODULE: core
                var n = 0
                fun one(): Comparator<String> = object : Comparator<String> {
                    override fun compare(a: String, b: String) = a.length - b.length
                    override fun reversed(): Comparator<String> { n = <<1|2>>; return super.reversed() }
                }
                // MODULE: app(core)
                fun two(): Comparator<String> = object : Comparator<String> {
                    override fun compare(a: String, b: String) = b.length - a.length
                    override fun thenComparing(o: Comparator<in String>): Comparator<String> {
                        n += <<1|2>>
                        return super.thenComparing(o)
                    }
                }
                fun result() = "" + one().reversed().compare("a", "bb") + two().thenComparing(one()).compare("a", "bb") + n
                """
            )
        assertUpdateMatchesNative(a, b)
    }

    @Test
    fun `a class that two modules have is refused with the place of the class below it`() {
        val (a, b) =
            versions(
                """
                // MODULE: core
                fun core() = "core"
                // FILE: Utils.kt
                fun unused() = 1
                // MODULE: app(core)
                <<|class More : Other(3) { override fun f() = super.f() + "more" }>>
                fun result() = core() + <<Other(1)|More()>>.f()
                // FILE: Utils.kt
                open class Other(val n: Int) { open fun f() = "app" + n }
                fun utils() = 2
                """
            )
        val lines = refusal(a, b).lines().filter { "needs bridge:sample.Other" in it }
        assertEquals(1, lines.size, "$lines")
        assertContains(lines[0], "App.kt:")
    }

    @Test
    fun `a super call for an object that has more interfaces in another module is refused`() {
        val (a, b) =
            versions(
                """
                // MODULE: core
                interface Named { fun name() = "named" }
                open class Old : Named { override fun name() = "old" + super.name() }
                open class New(<<|val more: Int = 1>>) : Named { override fun name() = "new" + super.name() }
                // MODULE: app(core)
                interface Sized { fun size() = 1 }
                class Below(<<|val less: Int = 1>>) : New(), Sized
                fun name(n: Named) = n.name()
                fun result() = name(Old()) + name(object : Named, Sized {}) + name(Below())<<| + "!">>
                """
            )
        val message = refusal(a, b)
        assertContains(message, "App.kt:")
        assertContains(message, "only in different modules")
    }

    @Test
    fun `a base class that no update can extend does not break the next one`() {
        val (a, b) =
            versions(
                """
                // PLAIN: lib
                abstract class Odd { fun a() = "odd"; internal abstract fun hidden(): Int }
                // MODULE: app(lib)
                interface First { fun name() = "first" }
                abstract class Mine : Odd() { fun mine() = 1 }
                interface Second : First { override fun name() = "second" }
                interface Third : First { override fun name() = "third" }
                open class A(<<|val more: Int = 1>>) : First { override fun name() = "a" + super.name() + <<1|2>> }
                <<|class N2 : Second
                class N3 : Third { override fun name() = "n" + super.name() }>>
                class K : Third { override fun name() = "k" + super.name() }
                fun old(n: First) = n.name()
                fun result() = old(A()) + old(K())<<| + old(N2()) + old(N3())>>
                """
            )
        assertUpdateMatchesNative(a, b)
    }

    @Test
    fun `an interface that only its package can name`() {
        val (a, b) =
            versions(
                """
                // PLAIN: lib
                // FILE: p/Hidden.java
                package p; interface Hidden { default String name() { return "hidden"; } }
                // FILE: p/Open.java
                package p; public interface Open extends Hidden { default String other() { return "other"; } }
                // MODULE: app(lib)
                fun result(): String = p.use()
                // FILE: p/Use.kt
                package p
                class Own : Hidden { override fun name() = "own" + super.name() }
                class Both : Open
                <<|class New : Open { override fun other() = "new" }>>
                fun old(o: Open): String = o.other()
                fun use(): String = old(Both())<<| + old(New())>>
                """
                    .trimIndent()
            )
        assertUpdateMatchesNative(a, b)
    }

    @Test
    fun `a class with an interface that only its package can name is refused`() {
        val (a, b) =
            versions(
                """
                // PLAIN: lib
                // FILE: p/Hidden.java
                package p; interface Hidden { default String name() { return "hidden"; } }
                // MODULE: app(lib)
                fun result(): String = p.use()
                // FILE: p/Use.kt
                package p
                open class Own(<<|val more: Int = 1>>) : Hidden { override fun name() = "own" + super.name() + <<1|2>> }
                fun use(): String = Own().name()
                """
                    .trimIndent()
            )
        val message = refusal(a, b)
        assertContains(message, "Use.kt:")
        assertContains(message, "p.Hidden")
    }

    @Test
    fun `an interface that only its package can name does not break other classes`() {
        val (a, b) =
            versions(
                """
                // PLAIN: lib
                // FILE: p/Hidden.java
                package p; interface Hidden { default String hid() { return "hidden"; } }
                // MODULE: app(lib)
                interface Shape { fun name() = "shape" }
                open class A(<<|val more: Int = 1>>) : Shape { override fun name() = "a" + super.name() + <<1|2>> }
                class B(<<|val less: Int = 1>>) : A(), Runnable { override fun run() {} }
                fun old(): Shape = object : Shape, Runnable { override fun run() {} }
                fun result(): String = A().name() + B().name() + old().name() + p.use()
                // FILE: p/Use.kt
                package p
                fun use(): String = (object : Hidden, sample.Shape {}).name()
                """
                    .trimIndent()
            )
        assertUpdateMatchesNative(a, b)
    }
}
