package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertNotEquals

/**
 * A name such as `sample/price()` alone does not say what it means: the function can move to
 * another module, and two modules can have one with the same name.
 */
class NamesTest {
    @Test
    fun `everything that moves to another module and changes there`() {
        assertUpdateMatchesNative(
            """
            // MODULE: core
            // FILE: Moved.kt
            fun price() = "10 EUR"
            val rate: Int get() = 1
            private fun helper() = "one"
            fun helped() = helper()
            val start = listOf(1)
            var count = 1
            fun Int.next() = this + 1
            inline fun twice(f: (Int) -> Int) = f(1) + f(2)
            fun omitted(n: Int = 1) = n
            suspend fun load() = 1
            fun referenced() = 1
            class Tax { fun rate() = 10 }
            object Config { val host = "a" }
            // MODULE: feature(core)
            fun down() = 1
            // MODULE: app(feature, core)
            fun functions() = price() + rate + helped() + 5.next() + omitted() + down() + up()
            fun values(): String { count++; return "" + start + count + Config.host + Tax().rate() }
            fun others() = "" + twice { it } + runBlocking { load() } + (::referenced)() + listOf(1).map(Int::next)
            fun result() = functions() + values() + others()
            // FILE: Up.kt
            fun up() = 1
            """,
            """
            // MODULE: core
            fun down() = 2
            // MODULE: feature(core)
            // FILE: Moved.kt
            fun price() = "20 EUR"
            val rate: Int get() = 2
            private fun helper() = "two"
            fun helped() = helper()
            val start = listOf(2)
            var count = 2
            fun Int.next() = this + 2
            inline fun twice(f: (Int) -> Int) = f(2) + f(4)
            fun omitted(n: Int = 2) = n
            suspend fun load() = 2
            fun referenced() = 2
            class Tax { fun rate() = 20 }
            object Config { val host = "b" }
            // FILE: Up.kt
            fun up() = 2
            // MODULE: app(feature, core)
            fun functions() = price() + rate + helped() + 5.next() + omitted() + down() + up()
            fun values(): String { count++; return "" + start + count + Config.host + Tax().rate() }
            fun others() = "" + twice { it } + runBlocking { load() } + (::referenced)() + listOf(1).map(Int::next)
            fun result() = functions() + values() + others()
            """,
        )
    }

    @Test
    fun `everything that moves into the module that starts the app`() {
        val use =
            """
            fun functions() = price() + rate + helped() + 5.next() + omitted()
            fun values(): String { count++; return "" + start + count + Config.host + Tax().rate() }
            fun result() = functions() + values()
            """
        assertUpdateMatchesNative(
            """
            // MODULE: core
            // FILE: Moved.kt
            fun price() = "10 EUR"
            val rate: Int get() = 1
            private fun helper() = "one"
            fun helped() = helper()
            val start = listOf(1)
            var count = 1
            fun Int.next() = this + 1
            fun omitted(n: Int = 1) = n
            class Tax { fun rate() = 10 }
            object Config { val host = "a" }
            // MODULE: app(core)
            $use
            """,
            """
            // MODULE: core
            // MODULE: app(core)
            $use
            // FILE: Moved.kt
            fun price() = "20 EUR"
            val rate: Int get() = 2
            private fun helper() = "two"
            fun helped() = helper()
            val start = listOf(2)
            var count = 2
            fun Int.next() = this + 2
            fun omitted(n: Int = 2) = n
            class Tax { fun rate() = 20 }
            object Config { val host = "b" }
            """,
        )
    }

    /** Its compiled code says `PriceKt.price()` before and after. */
    @Test
    fun `a module without the plugin keeps calling a function that has moved`() {
        val message =
            refusal(
                """
                // MODULE: core
                // FILE: Price.kt
                fun price() = 1
                // MODULE: feature
                fun other() = 1
                // PLAIN: ui(core, feature)
                fun ui() = price()
                // MODULE: app(ui, core, feature)
                fun result() = ui().toString()
                """,
                """
                // MODULE: core
                // MODULE: feature
                fun other() = 1
                // FILE: Price.kt
                fun price() = 2
                // PLAIN: ui(core, feature)
                fun ui() = price()
                // MODULE: app(ui, core, feature)
                fun result() = ui().toString()
                """,
            )
        assertContains(message, "the module 'core' changed sample/price()")
        assertContains(message, "'ui' uses this module without the plugin")
    }

    @Test
    fun `two modules with the same function`() {
        val others =
            """
            // MODULE: alpha
            fun price() = 1
            val rate: Int get() = 1
            fun label(n: Int = 1) = "alpha" + n
            // MODULE: core
            fun price() = 100
            val rate: Int get() = 100
            fun label(n: Int = 100) = "core" + n
            """
        assertUpdateMatchesNative(
            """
            $others
            // MODULE: feature(core)
            fun total() = price()
            // MODULE: app(alpha, feature)
            fun own() = price()
            fun result() = "" + total() + own()
            """,
            """
            $others
            // MODULE: feature(core)
            fun total() = "" + (price() + 5) + rate + label() + (::price)()
            // MODULE: app(alpha, feature)
            fun own() = "" + (price() + 5) + rate + label() + (::price)()
            fun result() = "" + total() + own()
            """,
        )
    }

    @Test
    fun `two modules with the same new function`() {
        assertUpdateMatchesNative(
            """
            // MODULE: alpha
            fun a() = 1
            // MODULE: core
            fun c() = 1
            // MODULE: feature(core)
            fun total() = "" + c()
            // MODULE: app(alpha, feature)
            fun result() = total() + a()
            """,
            """
            // MODULE: alpha
            fun a() = 1
            fun price() = 1
            val rates = listOf(1)
            inline fun both(f: () -> Int) = f() + 1
            // MODULE: core
            fun c() = 1
            fun price() = 100
            val rates = listOf(100)
            inline fun both(f: () -> Int) = f() + 100
            // MODULE: feature(core)
            fun total() = "" + c() + price() + rates + both { 1 }
            // MODULE: app(alpha, feature)
            fun result() = total() + a() + price() + rates + both { 1 }
            """,
        )
    }

    @Test
    fun `a function of a module without the plugin has the same name`() {
        val others =
            """
            // PLAIN: ui
            fun price() = 1
            val rate: Int get() = 1
            fun label(n: Int = 1) = "ui" + n
            fun String.slug() = "ui " + this
            inline fun <T> Iterable<T>.forEach(action: (T) -> Unit) { for (x in this) { action(x); action(x) } }
            // MODULE: core
            fun price() = 100
            val rate: Int get() = 100
            fun label(n: Int = 100) = "core" + n
            fun Int.slug() = "core " + this
            """
        assertUpdateMatchesNative(
            """
            $others
            // MODULE: feature(core)
            fun total() = price()
            // MODULE: app(ui, feature)
            fun own() = "" + price() + rate + label() + "a".slug()
            fun twice(): Int { var sum = 1; listOf(1, 2).forEach { sum += it }; return sum }
            fun result() = own() + total() + twice()
            """,
            """
            $others
            // MODULE: feature(core)
            fun total() = price() + 5
            // MODULE: app(ui, feature)
            fun own() = "" + (price() + 5) + rate + label() + "b".slug() + (::price)()
            fun twice(): Int { var sum = 0; listOf(1, 2).forEach { sum += it }; return sum }
            fun result() = own() + total() + twice()
            """,
        )
    }

    @Test
    fun `a function with another signature in a module without the plugin`() {
        val others =
            """
            // PLAIN: ui
            fun String.slug() = "ui " + this
            // MODULE: core
            fun Int.slug() = "core " + this
            """
        assertUpdateMatchesNative(
            """
            $others
            // MODULE: app(ui, core)
            fun result() = "a".slug() + 1.slug()
            """,
            """
            $others
            // MODULE: app(ui, core)
            fun result() = "b".slug() + 2.slug()
            """,
        )
    }

    /** The app has an entry point for the other one, and it is not that of this function. */
    @Test
    fun `a new function has the same name as one of a module without the plugin`() {
        assertUpdateMatchesNative(
            """
            // PLAIN: ui
            fun price() = 1
            // MODULE: feature(ui)
            fun total() = price()
            // MODULE: app(feature)
            fun result() = "" + total()
            """,
            """
            // PLAIN: ui
            fun price() = 1
            // MODULE: feature(ui)
            fun price() = 100
            fun total() = price()
            // MODULE: app(feature)
            fun result() = "" + total()
            """,
        )
    }

    @Test
    fun `functions that have the same name as one of Kotlin`() {
        fun app(n: Int) =
            """
            // PLAIN: ui
            fun arrayOf(x: Int) = x * 2
            fun arrayOfNulls(x: Int) = x * 3
            fun typeOf(x: Int) = x * 4
            // MODULE: app(ui)
            fun result() = "" + arrayOf($n) + arrayOfNulls($n) + typeOf($n)
            """
        assertUpdateMatchesNative(app(1), app(2))
    }

    /** Nobody in `feature` can see the internal one of `core`, so it does not override it. */
    @Test
    fun `internal members with the same name in two modules`() {
        fun app(core: String, feature: String) =
            """
            // MODULE: core
            interface Greeter { fun greet(): String }
            $core
            // MODULE: feature(core)
            fun other() = "a"
            $feature
            // MODULE: app(feature, core)
            fun result() = greeter().greet() + other()
            """
        assertUpdateMatchesNative(
            app("", "fun greeter(): Greeter = object : Greeter { override fun greet() = \"old\" }"),
            app(
                """
                open class Base : Greeter {
                    internal open fun name() = "base"
                    override fun greet() = name() + Second().name()
                }
                internal class Second : Base() { override fun name() = "second" }
                """,
                """
                class Child : Base() { internal fun name() = "child" }
                fun greeter(): Greeter = Child()
                """,
            ),
        )
    }

    @Test
    fun `references are equal if they mean the same function`() {
        fun app(n: Int) =
            """
            // MODULE: alpha
            fun price() = 1
            val rate: Int get() = 1
            // MODULE: core
            fun price() = 1
            val rate: Int get() = 1
            fun known(f: Any, p: Any) = "" + (f == ::price) + (p == ::rate) + $n
            // MODULE: feature(core)
            fun same() = known(::price, ::rate) + $n
            fun asked(f: Any, p: Any) = known(f, p) + $n
            // MODULE: app(alpha, feature)
            fun result() = same() + asked(::price, ::rate) + $n
            """
        assertUpdateMatchesNative(app(1), app(2))
    }

    /** `feature` offers the package of `a` as a whole, and that is not all of the package. */
    @Test
    fun `two modules without the plugin in one package`() {
        fun app(extra: String) =
            """
            // PLAIN: a
            fun a() = 1
            // PLAIN: b
            fun b() = 1
            fun unused() = 2
            // MODULE: feature(a)
            fun total() = a()
            // MODULE: app(b, feature)
            fun result() = "" + total() + b()$extra
            """
        assertUpdateMatchesNative(app(""), app(" + unused()"))
    }

    /** On the JVM there can be two if their classes have other names. */
    @Test
    fun `two files with the same name in one package`() {
        fun app(one: Int, two: Int) =
            """
            // MODULE: app
            fun result() = "" + first() + second()
            // FILE: a/Same.kt
            private fun helper() = $one
            private val start = listOf($one)
            fun first() = helper() + start[0]
            // FILE: b/Same.kt
            @file:JvmName("Second")
            private fun helper() = $two
            private val start = listOf($two)
            fun second() = helper() + start[0]
            """
        assertUpdateMatchesNative(app(1, 10), app(2, 10))
        assertUpdateMatchesNative(app(1, 10), app(1, 20))
    }

    /** The JVM loads the one of the module that comes first. */
    @Test
    fun `a class that is in two modules`() {
        fun app(rate: Int) =
            """
            // MODULE: alpha
            class Tax { fun rate() = $rate }
            // MODULE: core
            class Tax { fun rate() = $rate }
            // MODULE: feature(core)
            fun total() = Tax().rate() + $rate
            // MODULE: app(alpha, feature)
            fun result() = "" + total()
            """
        assertContains(
            refusal(app(1), app(2)),
            "'alpha' and 'core' both have the class sample.Tax",
        )
    }

    @Test
    fun `a class that is also in the module that starts the app`() {
        fun app(core: Int, own: Int) =
            """
            // MODULE: core
            class Tax { fun rate() = $core }
            fun total() = Tax().rate()
            // MODULE: app(core)
            class Tax { fun rate() = $own }
            fun result() = "" + total() + Tax().rate() + $core$own
            """
        val message = "the module that starts the app and 'core' both have the class sample.Tax"
        assertContains(refusal(app(1, 1), app(1, 2)), message)
        assertContains(refusal(app(1, 1), app(2, 1)), message)
    }

    /** Other modules do not see these changes, but they are in the class as well. */
    @Test
    fun `something private changes in a class that is in two modules`() {
        fun app(rate: Int, start: Int, isPrivate: String = "") =
            """
            // MODULE: alpha
            ${isPrivate}class Tax {
                private val start = $start
                private fun secret() = $rate
                fun rate() = secret() + start
            }
            fun alpha() = Tax().rate()
            // MODULE: core
            ${isPrivate}class Tax {
                private val start = 1
                private fun secret() = 1
                fun rate() = secret() + start
            }
            fun core() = Tax().rate()
            // MODULE: app(alpha, core)
            fun result() = "" + alpha() + core()
            """
        val message = "'alpha' and 'core' both have the class sample.Tax"
        assertContains(refusal(app(1, 1), app(2, 1)), message)
        assertContains(refusal(app(1, 1), app(1, 2)), message)
        assertContains(refusal(app(1, 1, "private "), app(2, 1, "private ")), message)
    }

    /** The update uses the class with the entry points of the module that it was compiled with. */
    @Test
    fun `code uses an unchanged class that is in two modules`() {
        fun app(n: Int) =
            """
            // MODULE: core
            open class Tax(start: Int) {
                protected val value = start + 1
                init { println(value) }
            }
            // MODULE: app(core)
            open class Tax(start: Int) {
                protected val value = start + 1
                init { println(value) }
                protected fun more() = 2
            }
            class Own : Tax(3) { fun total() = value + more() + $n }
            fun result() = "" + Own().total()
            """
        assertUpdateMatchesNative(app(1), app(2))
    }

    /** The number of a module has seven bits in front of the number of an entry point. */
    @Test
    fun `too many modules are refused in the store build`() {
        val app =
            Modules(
                """
                // MODULE: core
                fun price() = 1
                // MODULE: app(core)
                fun result() = "" + price()
                """
            )
        val message = app.compileHostWith((1..127).map { "m$it" })
        assertContains(message, "128 other modules")
        assertContains(message, "no more than 127")
    }

    /** Nothing in the source is different, only a line in the build file. */
    @Test
    fun `a module uses another one with the same function`() {
        fun app(uses: String, plugin: String) =
            """
            // $plugin: a
            fun price() = 1
            // $plugin: b
            fun price() = 100
            // MODULE: feature($uses)
            fun total() = price()
            // MODULE: app(feature, a, b)
            fun result() = "" + total()
            """
        assertUpdateMatchesNative(app("a", "MODULE"), app("b", "MODULE"))
        // the installed app has no way to the other one
        assertContains(
            refusal(app("a", "PLAIN"), app("b", "PLAIN")),
            "native API not in this app build",
        )
    }

    @Test
    fun `start values that use a property with the same name in two modules`() {
        fun app(alpha: Int, core: Int) =
            """
            // MODULE: alpha
            val base = listOf($alpha)
            // MODULE: core
            val base = listOf($core)
            // MODULE: feature(core)
            val sum = base.size + base.first()
            // MODULE: app(alpha, feature)
            val own = base.first() * 2
            fun result() = "" + sum + own
            """
        assertUpdateMatchesNative(app(1, 100), app(1, 200))
        assertUpdateMatchesNative(app(1, 100), app(2, 100))
    }

    /** It is in the app, but only a module without the plugin leads to it. */
    @Test
    fun `two apps that differ only behind a module without the plugin have different IDs`() {
        fun id(price: Int) =
            Modules(
                    """
                    // MODULE: core
                    fun price() = $price
                    // PLAIN: legacy(core)
                    fun legacy() = price()
                    // MODULE: app(legacy)
                    fun result() = "" + legacy()
                    """
                )
                .apply { compileHost() }
                .manifests()
                .getValue("app")
                .lines()
                .first()
        assertNotEquals(id(1), id(2))
    }
}
