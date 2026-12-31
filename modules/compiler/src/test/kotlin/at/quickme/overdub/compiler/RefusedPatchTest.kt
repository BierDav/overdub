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
                app("/old", "fun any(): Any = object { @Get(\"c\") fun call() = 1 }") to
                    "call is new",
                app("/old").replace("(@Get(\"a\") val", "(val") to "lost its annotations",
                app("/old", column = "b") to "Row is new or changed",
                app("/old", hasMore = false) to "Row.more():kotlin.Int is gone",
                app("/old").replace("\"x\"", "\"y\"") to "the default values of @Column",
            )
        for ((source, reason) in changes) {
            val messages = app.compilePatch(source, expectSuccess = false)
            assertContains(messages, reason)
            assertContains(messages, "Reflection would still see")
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
        val overrides =
            mapOf(
                "AbstractMutableMap<String, Int>() { override val entries = HashMap<String, Int>().entries; override fun put(key: String, value: Int) = null" to
                    "override val size get() = 9",
                "ArrayList<Int>() { val n = 1" to
                    "override fun toArray(): Array<Any?> = arrayOf(\"new\")",
            )
        for ((base, member) in overrides) {
            fun app(more: String) = "fun make(): Any = object : $base; $more }\nfun result() = make().toString()"
            val build = Build(app(""))
            build.compileHost()
            val message = build.compilePatch(app(member), expectSuccess = false)
            assertContains(message, Regex("App\\.kt:\\d+: .*Keep the inherited implementation or ship the override"))
        }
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
            data class Pick(val mode: Mode, val any: Enum<*>)
            fun pick() = Pick(Mode.A, Mode.A).any.name
            fun current(): Enum<*> = Mode.A
            fun result() = kind(Mode.A) + Mode.entries.map(::show) + some + current() + pick()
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
