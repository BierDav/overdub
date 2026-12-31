package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.host.asksForPermission
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What other compiler plugins, the JVM and the stores expect of the build that users install. */
class StoreBuildTest {
    @Test
    fun `an update can change a class with a generated serializer`() {
        val app = Build(serialized(""))
        app.compileHost()
        app.compilePatch(serialized(", val town: String = \"Linz\""))
        assertEquals("""{"name":"Ada"}""", app.run(app.host, patched = false))
        assertEquals("""{"name":"Ada","town":"Linz"}""", app.run(app.host, patched = true))
    }

    @Test
    fun `a plugin that writes its code after Overdub is refused`() {
        val late =
            Build(
                serialized(""),
                arguments = { all ->
                    all.map {
                        it.replace(
                            "=org.jetbrains.kotlinx.serialization>at.quickme.overdub",
                            "=at.quickme.overdub>org.jetbrains.kotlinx.serialization",
                        )
                    }
                },
            )
        val messages =
            late.compile(
                late.host,
                "mode" to "host",
                "manifest" to late.manifest.path,
                expectSuccess = false,
            )
        assertContains(messages, "has no code yet")
        assertContains(messages, "before at.quickme.overdub")
    }

    private fun serialized(more: String) =
        """
        import kotlinx.serialization.*
        import kotlinx.serialization.json.Json
        @Serializable class Person(val name: String$more)
        private val json = Json { encodeDefaults = true }
        fun result(): String = json.encodeToString(json.decodeFromString<Person>("{\"name\":\"Ada\"}"))
        """

    @Test
    fun `a generated class with very many fields still fits into the JVM`() {
        val app = Build(large(1))
        app.compileHost()
        assertEquals("3 old", app.run(app.host, patched = false))
        app.compilePatch(large(1, "new"))
        assertEquals("3 new", app.run(app.host, patched = true))
        val messages = app.compilePatch(large(2), expectSuccess = false)
        assertContains(messages, "changed, but the installed app has no entry for it")
    }

    @Test
    fun `a start value that goes away in such a class does not run`() {
        fun app(field: String, block: String) =
            large(1, more = "$field\n init { $block }").replace("fun result()", "fun sum()") +
                """
                var calls = 0
                fun next() = ++calls
                fun result() = Large().id.toString() + " " + calls
                """
        assertPatchMatchesNative(app("var id = next()", "id += 0"), app("var id: Int", "id = 7"))
    }

    @Test
    fun `what keep names stays native`() {
        fun app(kept: Int, other: Int) =
            """
            class Fast { val start = $kept; fun step() = start * $kept }
            fun hot() = $kept
            fun result() = "" + Fast().step() + hot() + $other
            """
        val app = Build(app(1, 1))
        app.compileHost("keep" to "sample.Fast|hot")
        for (line in app.manifestLines()) if (line.startsWith("F\t") && "result" !in line)
            assertContains(line, "F\t-1\t")
        app.compilePatch(app(1, 2), options = arrayOf("keep" to "sample.Fast|hot"))
        assertEquals("112", app.run(app.host, patched = true))
        // also if the build file no longer names them
        val messages = app.compilePatch(app(2, 2), expectSuccess = false)
        for (name in listOf("hot", "step")) assertContains(
            messages,
            Regex("$name\\(.*installed app has no entry"),
        )
    }

    @Test
    fun `an update cannot replace or add what keep names`() {
        fun app(more: String, start: String = "1", first: String = "val first = 1") =
            """
            fun build(n: Int) = listOf(n)
            val base = build(1)
            val table = build($start)
            $first
            $more
            fun result() = "" + table + base + first + Fast().step() + hot(1)
            """
        val fast = "class Fast { fun step() = 1 }"
        val hot = "fun hot(n: Int) = n"
        val keep = "keep" to "sample.Fast|hot|table|first"
        val app = Build(app("$fast\n$hot"), Build.DEFAULTS)
        app.compileHost(keep)
        val changes =
            mapOf(
                "hot" to app("$fast\nfun hot(n: Long) = n"),
                "step" to
                    app(
                        "class Fast : Comparable<Fast> { fun step() = 1; override fun compareTo(other: Fast) = 0 }\n$hot"
                    ),
                "more" to app("class Fast { fun step() = 1; fun more() = 1 }\n$hot"),
                "table" to app("$fast\n$hot", start = "2"),
                "constructor" to app("class Fast(val n: Int = 1) { fun step() = 1 }\n$hot"),
                "state" to app("class Fast { val n = 1; fun step() = 1 }\n$hot"),
                "type" to app("$fast\n$hot", first = "val first = 1L"),
            )
        for ((name, changed) in changes) assertContains(
            app.compilePatch(changed, expectSuccess = false, options = arrayOf(keep)),
            "always stays native because of `keep`",
            message = name,
        )
        app.compilePatch(app("$fast\n$hot").replace("\"\" +", "\"new\" +"), options = arrayOf(keep))
    }

    @Test
    fun `a value that keep names follows a changed one at the next start`() {
        fun app(n: Int) =
            """
            fun build(n: Int) = listOf(n)
            val base = build($n)
            val table = build(base[0])
            fun result() = "" + base + table
            """
        val keep = "keep" to "table"
        val app = Build(app(1), Build.DEFAULTS)
        app.compileHost(keep)
        assertContains(
            app.compilePatch(app(2), options = arrayOf(keep)),
            "table was computed from a changed value and keeps its old value in a running app",
        )
        assertEquals("[2][2]", app.run(app.host, patched = true))
    }

    @Test
    fun `a data class with very many colors`() {
        val tint = "@JvmInline value class Tint(val value: ULong)\n"
        for (count in listOf(70, 76, 80, 109)) {
            val fields = (1..count).joinToString { "val c$it: Tint" }
            store(tint + "data class Row($fields)")
        }
    }

    @Test
    fun `constructors that only the checks make too large`() {
        for (count in listOf(60, 80, 88, 110)) store(
            "data class Row(${(1..count).joinToString { "val c$it: Int" }})"
        )
        store("class Row { ${lines(400) { "val f$it = listOf(1, 2).map { it + 1 }.size" }} }")
        store(
            """
            var calls = 0
            class Row { ${lines(800) { """var f$it = "a".length""" }}
            ${lines(500) { "init { calls++ }" }} }
            """
        )
    }

    @Test
    fun `a constructor grows with its fields and not with their square`() {
        fun app(fields: Int, value: String): String {
            val all = (1..fields).joinToString { "val c$it: Int" }
            val arguments = (1..fields).joinToString()
            // each reads the one before it: a getter that only returns a field starts no update
            val chain =
                (1..fields).joinToString("; ") { "val v$it = ${if (it == 1) 0 else "v${it - 1}"}" }
            return "class Row($all) { val more = $value; $chain }\n" +
                "fun result() = \"\" + Row($arguments).run { c$fields + more }"
        }
        fun size(fields: Int): Long {
            val app = Build(app(fields, "c1"))
            app.compileHost()
            app.compilePatch(app(fields, "c2"))
            assertEquals("${fields + 2}", app.run(app.host, patched = true))
            return File(app.host, "sample/Row.class").length()
        }
        val small = size(25)
        val large = size(50)
        assertTrue(large < 2.4 * small, "$small bytes for 25 fields, $large for 50")
        size(200)
    }

    @Test
    fun `an update that starts inside of a constructor counts from there`() {
        // only a constructor with many parameters shares them
        val more = (1..12).joinToString { "val c$it: Int = $it" }
        fun app(version: String) =
            """
            var start: Runnable? = null
            fun begin(): Int { start?.run(); return 0 }
            class InBlock(val a: Int, val b: Int, $more) {
                val before = "first"
                init { start?.run() }
                val after = "$version" + a
                init { last = "$version" + b }
            }
            class InField(val a: Int, val b: Int, $more) {
                val before = "first"
                val begun = begin()
                val after = "$version" + a
                val more = "$version" + b
            }
            class InGetter(val a: Int, val b: Int, $more) {
                val begun get() = begin()
                val sum = c1 + c2
                val rest = c3 + c4
                val before = "first" + begun
                val after = "$version" + a
                val more = "$version" + b
            }
            var last = ""
            fun inBlock() = InBlock(1, 2).run { before + " " + after + " " + last }
            fun inField() = InField(1, 2).run { before + " " + after + " " + more }
            fun inGetter() = InGetter(1, 2).run { before.dropLast(1) + " " + after + " " + more }
            """
        val app = Build(app("old"))
        app.compileHost()
        for (name in listOf("InBlock", "InField", "InGetter")) {
            val code = File(app.host, "sample/$name.class").readText(Charsets.ISO_8859_1)
            assertContains(code, "overdubCheckAny", message = name)
        }
        app.compilePatch(app("new"))
        for (name in listOf("inBlock", "inField", "inGetter")) Compiler.classLoader(app.host).use {
            loader ->
            val code = loader.loadClass("sample.AppKt")
            val install = Runnable {
                Compiler.install(loader, app.patch.readBytes(), "sample.Host")
            }
            code.getMethod("setStart", Runnable::class.java).invoke(null, install)
            assertEquals("first new1 new2", code.getMethod(name).invoke(null))
        }
    }

    /** The library calls the app back, or the app looks like a library. */
    @Test
    fun `code that could start an update counts as such`() {
        val more = (1..12).joinToString { "val c$it: Int = $it" }
        val values =
            listOf(
                """"${'$'}p"""",
                "p == Pass",
                "own.size",
                "other.toList()",
                "listOf(2, 1).sortedWith { a, b -> begin() + a - b }",
                "hashSetOf(p)",
                "Kind.FIRST",
                "top",
                "org.jetbrains.compose.app.begun()",
                "enumValueOf<Kind>(\"FIRST\")",
                "enumValues<Kind>().size",
                "Class.forName(\"sample.Kind\")",
            )
        for (value in values) {
            fun app(version: String) =
                """
                var start: Runnable? = null
                fun begin(): Int { start?.run(); return 0 }
                object Pass
                class Loud { override fun toString() = "" + begin(); override fun hashCode() = begin(); override fun equals(other: Any?) = begin() == 0 }
                class Own : AbstractList<Int>() { override val size get() = begin(); override fun get(index: Int) = 0 }
                enum class Kind { FIRST; val x = begin() }
                class First(p: Any, own: List<Int>, other: Sequence<Int>, $more) {
                    val sum = c1 + c2
                    val before = $value
                    val after = "$version" + c1
                    val more = "$version" + c2
                    val rest = c3 + c4
                }
                fun result() = First(Loud(), Own(), sequence { yield(begin()) }).run { after + " " + more }
                // FILE: Top.kt
                package sample
                val top = begin()
                // FILE: Lookalike.kt
                package org.jetbrains.compose.app
                fun begun() = sample.begin()
                """
            val app = Build(app("old"))
            app.compileHost()
            app.compilePatch(app("new"))
            Compiler.classLoader(app.host).use { loader ->
                val code = loader.loadClass("sample.AppKt")
                val install = Runnable {
                    Compiler.install(loader, app.patch.readBytes(), "sample.Host")
                }
                code.getMethod("setStart", Runnable::class.java).invoke(null, install)
                assertEquals("new1 new2", code.getMethod("result").invoke(null), value)
            }
        }
    }

    @Test
    fun `looking for an update again counts for the size`() {
        for (type in listOf("Int", "String")) for (count in listOf(600, 680)) {
            val value = if (type == "Int") "1" else "\"\""
            store(
                "fun g(): $type = $value\nclass Row(p: Int) { ${lines(count) { "val f$it = g()" }} }"
            )
        }
    }

    /**
     * The super constructor can be large as well, and each check with the shared array is longer.
     */
    @Test
    fun `a large call of the super constructor counts for the size`() {
        val names = (1..127).joinToString { "p$it" }
        val lists = (1..3).joinToString { "listOf<Any?>($names)" }
        val old =
            """
            // MODULE: core
            @JvmInline value class Tint(val value: ULong)
            open class Base(a: Any, b: Any, c: Any)
            class Row(${(1..127).joinToString { "p$it: Tint" }}) : Base($lists) {
                ${(1..866).joinToString("\n") { "val f$it: Tint = p127" }}
            }
            // MODULE: app(core)
            fun result() = "a"
            """
        assertUpdateMatchesNative(old, old.replace("\"a\"", "\"b\""))
    }

    private fun lines(count: Int, line: (Int) -> String) =
        (1..count).joinToString("\n", "\n", "\n") { line(it) }

    /** The compiler says "Method too large" if Overdub adds too much. */
    private fun store(code: String) {
        Build("$code\nfun result() = \"\"").compileHost()
    }

    private fun large(first: Int, end: String = "old", more: String = "") =
        """
        class Large {
            var f0 = "a".length * $first
            ${(1 until FIELDS).joinToString("\n            ") { """var f$it = "a".length""" }}
            fun sum() = f0 + f1 + f${FIELDS - 1}
            $more
        }
        fun result() = "${"$"}{Large().sum()} $end"
        """

    @Test
    fun `functions of Apple that need a reason in the Info plist are known`() {
        val asking =
            listOf(
                "requestRecordPermission",
                "recordPermission",
                "requestAccessForMediaType",
                "requestLocation",
                "startMonitoringForRegion",
                "requestFullAccessToEventsWithCompletion",
                "requestAccessForEntityType",
                "requestWhenInUseAuthorization",
                "requestTrackingAuthorizationWithCompletionHandler",
                "authorizationStatusForMediaType",
                "evaluatePolicy",
                "startUpdatingLocation",
                "startActivityUpdatesToQueue",
            )
        assertEquals(asking, asking.filter { asksForPermission("platform.CoreLocation", it) })
        val others =
            listOf(
                "setTitle",
                "setCategory",
                "startRunning",
                "startAnimating",
                "startMonitoring",
                "startActivityWithDate",
                "requestImage",
                "access",
            )
        assertEquals(emptyList(), others.filter { asksForPermission("platform.AVFAudio", it) })
        assertFalse(
            asksForPermission("platform.UserNotifications", "requestAuthorizationWithOptions"),
            "push messages need no text",
        )
    }

    private companion object {
        const val FIELDS = 1_500
    }
}
