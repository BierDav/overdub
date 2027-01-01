package at.quickme.overdub.compiler

import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Changes that cannot be an update have to fail the patch build, or the loader. */
class RefusedPatchTest {
    @Test
    fun `patch for another app version is refused`() {
        val first = Build("fun result(): String = \"a\"")
        val second = Build("fun other() = 1\nfun result(): String = \"c\"")
        first.compileHost()
        second.compileHost()
        first.compilePatch("fun result(): String = \"b\"")
        val e =
            assertFailsWith<InvocationTargetException> {
                second.run(second.host, patched = true, patch = first.patch)
            }
        assertContains(e.targetException.message.orEmpty(), "the update is for app build")
    }

    /** Retrofit, Gson and the bridge of a web view look for annotations while the app runs. */
    @Test
    fun `annotations that reflection reads`() {
        fun app(
            path: String,
            more: String = "",
            end: String = "",
            column: String = "a",
            hasMore: Boolean = true,
        ) =
            """
            annotation class Get(val path: String)
            @Retention(AnnotationRetention.BINARY) annotation class Quiet(val why: String)
            @RequiresOptIn annotation class Risky
            interface Shop { @Get("$path") fun songs(): String }
            class Song(@Get("a") val name: String) { fun title() = name $end }
            @Suppress("unused") @Retention(AnnotationRetention.RUNTIME) annotation class Column(val name: String = "x")
            @Column("$column") class Row { ${if (hasMore) "@Column fun more() = 1" else ""} }
            $more
            fun result(): String =
                Shop::class.java.getMethod("songs").getAnnotation(Get::class.java).path + Song("x").title()
            """
        val app = Build(app("/old"), Build.DEFAULTS)
        app.compileHost()
        val changes =
            mapOf(
                app("/new") to "songs is new or changed",
                app("/old", "class Other(@Get(\"b\") val name: String)") to
                    "name is new or changed",
                app("/old", "fun any(): Any = object { @Get(\"c\") fun call() = 1 }", "+ any()") to
                    "call has annotations",
                app("/old").replace("(@Get(\"a\") val", "(val") to "lost its annotations",
                app("/old", column = "b") to "Row is new or changed",
                app("/old", hasMore = false) to "Row.more():kotlin.Int is gone",
                app("/old").replace("\"x\"", "\"y\"") to "the default values of @Column",
            )
        for ((source, reason) in changes) {
            val messages = app.compilePatch(source, expectSuccess = false)
            assertContains(messages, reason)
            assertContains(messages, "If nobody reads them, give the annotation class")
        }
        val harmless = "@Quiet(\"b\") @Deprecated(\"c\") @Risky class New"
        app.compilePatch(app("/old", harmless, "+ \"!\""))
        assertEquals("/oldx!", app.run(app.host, patched = true))
    }

    @Test
    fun `call that the installed app cannot reach refuses the patch build`() {
        val app = Build("fun result(): String = \"a\"")
        app.compileHost()
        val messages =
            app.compilePatch(
                "fun result(): String = java.util.Currency.getInstance(\"EUR\").symbol",
                expectSuccess = false,
            )
        assertContains(messages, "native API not in this app build")
        assertTrue(!app.patch.exists(), "a refused patch must not leave a file behind")
    }

    @Test
    fun `refusal file points through new helpers to a missing API and the suggested store build works`() {
        val old = "fun result(): String = \"a\""
        val app = Build(old)
        app.compileHost()
        val changed =
            """
            fun result(): String = price()
            fun price() = if (currency() != null) "EUR" else "?"
            // FILE: Money.kt
            package sample
            fun currency() = java.util.Currency.getInstance("EUR") ?: java.util.Currency.getInstance("USD")
            """
        val refused = File(app.patch.parentFile, "refused.txt")
        app.compilePatch(changed, options = arrayOf("refused" to refused.path))
        val reason = refused.readLines().single()
        assertContains(reason, "Money.kt:2")
        assertContains(reason, "result -> price -> sample/currency()")
        assertContains(
            reason,
            "native API not in this app build: call:java.util.Currency.getInstance",
        )
        val api = "java.util/Currency"
        assertContains(reason, "overdub { api.add(\"$api\") }")
        assertTrue(!app.patch.exists())
        val next = Build(old, Build.API + api)
        next.compileHost()
        next.compilePatch(changed)
        assertEquals("EUR", next.run(next.host, patched = true))
    }

    @Test
    fun `a missing API in another module names the module that needs the call`() {
        val old =
            """
            // MODULE: core
            fun price() = "old"
            // MODULE: app(core)
            fun result() = price()
            """
        val message =
            refusal(
                old,
                old.replace("\"old\"", "java.util.Currency.getInstance(\"EUR\").toString()"),
            )
        assertContains(message, "core Core.kt:6")
        assertContains(message, "in the next store build of 'core'")
        assertTrue("api.add(\"…\")" !in message)
    }

    @Test
    fun `changed reified function names its module and the caller that copied it`() {
        val old =
            """
            // MODULE: core
            inline fun <reified T> matches(x: Any) = x is T
            // MODULE: app(core)
            fun result() = if (matches<String>("test")) "yes" else "no"
            """
        val message = refusal(old, old.replace("x is T", "x !is T"))
        assertContains(message, "App.kt:6: sample/result()")
        assertContains(message, "matches with a reified type is in another module and has changed")
        assertEquals(1, message.lineSequence().count { "matches with a reified type" in it })
        assertContains(message, "Keep matches in 'core' unchanged")
    }

    @Test
    fun `code that only the back end of the compiler refuses is an error`() {
        val app = Build("fun result(): String = \"a\"")
        app.compileHost()
        val clash = "fun a(x: List<Int>) = 1\nfun a(x: List<String>) = 2\n"
        val messages =
            app.compilePatch(clash + "fun result(): String = \"b\"", expectSuccess = false)
        assertContains(messages, "platform declaration clash")
    }

    @Test
    fun `new subclass that overrides a Java collection member through a Kotlin class is refused`() {
        fun app(extra: String, create: String) =
            """
            open class Names : java.util.LinkedHashMap<String, Int>()
            $extra
            fun names(): Names = $create
            fun result(): String = "" + names().size
            """
        val app = Build(app("", "Names()"))
        app.compileHost()
        val messages =
            app.compilePatch(
                app("class Many : Names() { override val size: Int get() = 9 }", "Many()"),
                expectSuccess = false,
            )
        assertContains(messages, "size")
        assertContains(messages, "App.kt:7: names -> sample.Many")
        assertContains(messages, "Keep the inherited implementation")
    }

    /** Native code would call the old one without a word. */
    @Test
    fun `an override that native code cannot reach is refused`() {
        fun app(more: String) =
            "fun make(): Any = object : ArrayList<Int>() { val n = 1; $more }\nfun result() = make().toString()"
        val build = Build(app(""))
        build.compileHost()
        val new = app("override fun toArray(): Array<Any?> = arrayOf(\"new\")")
        val message = build.compilePatch(new, expectSuccess = false)
        val refusal = "App\\.kt:\\d+: .*Keep the inherited implementation or ship the override"
        assertContains(message, Regex(refusal))
    }

    /** An entry of the update would end in a `ClassCastException` there. */
    @Test
    fun `a library that needs a real enum refuses a changed one`() {
        fun app(entries: String, use: String) =
            """
            enum class Mode { $entries }
            class Holder<T : Enum<T>>(val value: T)
            fun result(): String { val all = mutableMapOf(Mode.A to 1); return "" + $use }
            """
        val uses =
            mapOf(
                "EnumMap" to "java.util.EnumMap<Mode, Int>(all)",
                "of" to "java.util.EnumSet.of(Mode.A)",
                "Holder" to "Holder(Mode.A)",
            )
        for ((name, use) in uses) {
            val app = Build(app("A, B", use), Build.DEFAULTS)
            app.compileHost()
            assertContains(
                app.compilePatch(app("A, B, C", use), expectSuccess = false),
                "$name needs a real enum, and Mode exists only in the update or is replaced by it",
            )
            // the enum itself is as before
            app.compilePatch(app("A, B", "$use + 1"))
        }
    }

    /** Here the build cannot see what the value is, so it must not leave the result to luck. */
    @Test
    fun `code for any enum refuses the entries of an update`() {
        fun app(entries: String) =
            """
            enum class Mode { $entries }
            fun kind(x: Any?) = if (x is Enum<*>) "enum" else "other"
            fun show(x: Enum<*>) = x.name
            val some: Enum<*> = Mode.A
            fun inArray(): String { val all: Array<out List<Enum<*>>> = arrayOf(listOf(Mode.A)); return show(all[0][0]) }
            enum class Row(val e: Enum<*>) { X(Mode.A) }
            class Page(val n: Int) : java.io.Serializable
            fun put(x: java.io.Serializable) = "" + x
            fun twoWays(b: Boolean): String { val to = if (b) Mode.A else Page(1); return put(if (to is Page) to else to) }
            fun all(vararg x: Enum<*>) = x.size
            fun spread() = all(*Mode.values())
            class Made(val e: Enum<*>) { constructor(n: Int) : this(Mode.values()[n]) }
            fun Enum<*>.title() = name
            fun reference(): String { val f = Mode.A::title; return f() }
            fun written(): Int { val l = arrayOfNulls<Enum<*>>(1); l[0] = Mode.B; return l.size }
            fun more() = twoWays(true) + spread() + Made(0).e + reference() + written() + Row.X.e
            data class Pick(val mode: Mode, val any: Enum<*>)
            fun pick() = Pick(Mode.A, Mode.A).any.name
            fun current(): Enum<*> = Mode.A
            fun result() = kind(Mode.A) + Mode.entries.map(::show) + some + current() + pick() + inArray() + more()
            """
        val app = Build(app("A, B"), Build.DEFAULTS)
        app.compileHost()
        val messages = app.compilePatch(app("A, B, C"), expectSuccess = false)
        val onlyInUpdate = "exists only in the update or is replaced by it"
        assertContains(messages, "a check for Enum does not find the entries of an enum")
        assertContains(messages, "map needs a real enum, and Mode $onlyInUpdate")
        assertContains(messages, "current needs a real enum, and Mode $onlyInUpdate")
        assertContains(messages, "Pick needs a real enum, and Mode $onlyInUpdate")
        assertContains(messages, "some needs a real enum, and Mode $onlyInUpdate")
        for (f in
            listOf(
                "inArray",
                "twoWays",
                "spread",
                "Made'.<init>",
                "reference",
                "written",
                "Row",
            )) assertContains(messages, f)
    }

    /** An array is only one thing for the JVM: a `Shape[]` is no `Named[]` and no `Enum[]`. */
    @Test
    fun `an array of a class of the update that cannot be what the app needs`() {
        fun app(entry: String, more: String, use: String) =
            """
            interface Shape { fun area(): Int }
            interface Named { val name: String }
            open class Both : Shape, Named { override fun area() = 1; override val name = "both" }
            enum class Mode { A, B$entry }
            fun sum(all: Array<out Shape>) = all.sumOf { it.area() }
            fun names(x: Any?) = (x as Array<Named>).size
            fun grid(x: Any?) = (x as Array<Array<Shape>>).size
            fun anyEnum(x: Array<out Enum<*>>) = x.size
            inline fun <reified T> Any.isA() = this is T
            $more
            fun result() = "" + $use
            """
        val app = Build(app("", "", "1"), Build.DEFAULTS)
        app.compileHost()
        fun refused(use: String) =
            app.compilePatch(
                app(
                    ", C",
                    """
                    class Line : Shape, Named { override fun area() = 2; override val name = "line" }
                    class Dot : Shape { override fun area() = 3 }
                    """,
                    use,
                ),
                expectSuccess = false,
            )
        val line =
            "Line exists only in the update or is replaced by it, so the installed app cannot"
        assertContains(
            refused("sum(arrayOf(Line()))"),
            Regex(
                "$line take an array of it as an Array<Named>, which App.kt:\\d+ has. " +
                    "Use a list or arrayOf<Named>\\(…\\)"
            ),
        )
        assertContains(
            refused("grid(arrayOf(arrayOf(Dot())))"),
            Regex("cannot take an array of it as an Array<Array<Shape>>, which App.kt:\\d+ has"),
        )
        for ((use, name) in
            listOf(
                "anyEnum(Mode.values())" to "anyEnum needs a real enum",
                "maxOf(Mode.A, Mode.B, Mode.A, Mode.B)" to "maxOf needs an Array<Comparable>",
                "Mode.values().also { it.sort() }.size" to "sort needs an Array<Comparable>",
            )) assertContains(refused(use), "$name, and Mode exists only in the update")
        for (check in
            listOf(
                "as? Array<Mode>)?.size",
                "as? Array<Array<Mode>>)",
                "as Any).isA<Array<Mode>>()",
            )) assertContains(
            refused("((arrayOf(1) as Any) $check"),
            Regex("a check for an Array<.*Mode>+ cannot tell it from other arrays, because Mode"),
        )
        assertContains(
            refused("(Array<Dot>::class == Array<Dot>::class)"),
            "the class of an array of something that exists only in the update",
        )
    }

    @Test
    fun `an enum of the update does not affect code for others`() {
        fun app(entries: String) =
            """
            enum class Mode { $entries }
            enum class Other { X, Y }
            fun <T : Enum<T>> names(l: List<T>) = l.joinToString { it.name.lowercase() }
            val label: (Enum<*>) -> String = { it.name }
            fun keep(x: ArrayList<String>): Any = x as java.io.Serializable
            inline fun <T : Enum<T>> T.or(o: T?): T { val me = this; return o ?: me }
            fun result() = names(Other.entries) + label(Other.X) + keep(arrayListOf("k")) + Mode.A.or(Mode.entries.last()) + Mode.entries.size
            """
        assertPatchMatchesNative(app("A, B"), app("A, B, C"), Build.DEFAULTS)
    }

    /** The installed app has no class for an object with this interface that it can compare. */
    @Test
    fun `a new enum cannot be sorted if no installed one has its interface`() {
        fun app(enum: String, use: String) =
            """
            interface Priced { val price: Int }
            $enum
            fun isOrdered(x: Any) = x is Comparable<*>
            fun result(): Any = $use
            """
        val app = Build(app("", "isOrdered(1)"), Build.DEFAULTS)
        app.compileHost()
        val fruit = "enum class Fruit(override val price: Int) : Priced { PEAR(5), APPLE(1) }"
        fun refused(use: String) = app.compilePatch(app(fruit, use), expectSuccess = false)
        assertContains(refused("isOrdered(Fruit.PEAR)"), "a check for Comparable needs a real enum")
        assertContains(refused("java.util.TreeSet(Fruit.entries)"), "TreeSet needs a real enum")
        assertContains(
            refused("Fruit.entries.sortedWith(compareByDescending { it })"),
            "needs a real enum, and Fruit exists only in the update",
        )
    }

    @Test
    fun `changed resource with a rewritten accessor refuses the patch build`() {
        fun app(hash: Int, position: String) =
            """
            fun packed(position: String) = lazy { "text at " + position }
            @delegate:org.jetbrains.compose.resources.ResourceContentHash($hash)
            val title: String by packed("$position")
            fun result(): String = title
            // FILE: Resources.kt
            package org.jetbrains.compose.resources
            annotation class ResourceContentHash(val hash: Int)
            """
        val app = Build(app(1, "a1"))
        app.compileHost()
        val messages = app.compilePatch(app(2, "b1"), expectSuccess = false)
        assertContains(messages, "resource changed or is new (title")
    }

    @Test
    fun `removed start value that did something refuses the patch build`() {
        fun app(value: String) =
            """
            val log = ArrayList<String>()
            $value
            fun result(): String = log.size.toString()
            """
        val app = Build(app("val old = log.add(\"started\")"))
        app.compileHost()
        val messages = app.compilePatch(app(""), expectSuccess = false)
        assertContains(messages, "old was removed, but computing it had an effect")
    }

    @Test
    fun `new start value that depends on the time refuses the patch build`() {
        val app = Build("fun result(): String = \"a\"")
        app.compileHost()
        val messages =
            app.compilePatch(
                "val start = System.nanoTime()\nfun result(): String = \"b\" + (start > 0)",
                expectSuccess = false,
            )
        assertContains(messages, "start is new, and its start value depends on when it is computed")
    }
}
