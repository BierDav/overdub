package at.quickme.overdub.compiler

import java.io.File
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Such as the object with `@JavascriptInterface` that an app gives to a web view. One of an update
 * has no annotations, so only the installed app can make it.
 */
class AnnotatedObjectsTest {
    private fun app(value: String, name: String = "load") =
        """
        annotation class Get(val path: String)
        interface Api { fun load(): String }
        fun api(): Api = object : Api { @Get("x") override fun load() = "$name" }
        fun Api.path() = this::class.java.getMethod("load").getAnnotation(Get::class.java).path
        fun value() = "$value"
        fun result() = api().path() + api().load() + value()
        """

    private fun build(source: String) = Build(source).also { it.compileHost(UNIVERSAL) }

    @Test
    fun `an update that has nothing to do with it`() {
        val app = build(app("a"))
        app.compilePatch(app("b"), options = arrayOf(UNIVERSAL))
        assertEquals("xloadb", app.run(app.host, patched = true))
    }

    @Test
    fun `an update that changes it is refused`() {
        val app = build(app("a"))
        val messages =
            app.compilePatch(
                app("a", name = "new"),
                expectSuccess = false,
                options = arrayOf(UNIVERSAL),
            )
        assertContains(messages, "load has annotations")
    }

    /** Another build of the app gets the same update, for example one for another kind of phone. */
    @Test
    fun `an app with another version of it needs a new build`() {
        // then an update only fits the one build that it was made for
        if (Compiler.hasOtherPlugin) return
        val app = build(app("a"))
        app.compilePatch(app("b"), options = arrayOf(UNIVERSAL))
        val same = build(app("other"))
        assertEquals("xloadb", same.run(same.host, patched = true, patch = app.patch))
        val other = build(app("a", name = "other"))
        val e =
            assertFailsWith<InvocationTargetException> {
                other.run(other.host, patched = true, patch = app.patch)
            }
        assertContains(e.targetException.message.orEmpty(), "this update needs a body for entry")
    }

    /** Each has the object somewhere else, and `value()` or its caller changes. */
    @Test
    fun `other places that make such an object`() {
        val places =
            mapOf(
                "a default value" to
                    """
                    fun show(a: Api = $OBJECT) = a.path()
                    fun other() = show()
                    fun result() = show() + "<<1|2>>"
                    """,
                "an inline function" to
                    """
                    inline fun api(): Api = $OBJECT
                    fun other() = api().path()
                    fun result() = api().path() + "<<1|2>>"
                    """,
                "a class that is replaced" to
                    """
                    open class Base
                    class Maker<<| : Base()>> { fun api(): Api = $OBJECT }
                    fun result() = Maker().api().path() + "<<1|2>>"
                    """,
                "a new class" to
                    """
                    <<|class Maker { fun api(): Api = $OBJECT }>>
                    fun result() = <<""|Maker().api().path()>>
                    """,
                "a property with another type" to
                    """
                    val api: <<Api?|Api>> = $OBJECT
                    fun result() = api<<!!|>>.path()
                    """,
                "a parameter with the annotation" to
                    """
                    fun api(): Api = object : Api {
                        override fun load() = with("")
                        fun with(@Get("x") id: String) = id + "<<1|2>>"
                    }
                    fun result() = api().load()
                    """,
                "a getter with the annotation" to
                    """
                    fun api(): Any = object { @get:Get("x") val load = "<<1|2>>" }
                    fun result() = api().hashCode().toString()
                    """,
                "a class with one more field" to
                    """
                    class Maker { val api: Api = $OBJECT; <<|val more = "2">> }
                    fun result() = Maker().run { api.path()<<| + more>> }
                    """,
            )
        val wrong = places.filterValues { code ->
            val (a, b) = versions("$START$code")
            val messages = runCatching {
                build(a).compilePatch(b, false, options = arrayOf(UNIVERSAL))
            }
            "such as @Get" !in messages.getOrDefault("")
        }
        assertEquals(emptySet(), wrong.keys, "these updates have to be refused")
    }

    @Test
    fun `annotations that an object only inherits`() {
        val (a, b) =
            versions(
                """
                annotation class Get(val path: String)
                abstract class Base {
                    @Get("f") fun one() = 1
                    fun two(@Get("p") id: String) = id
                    @get:Get("g") val three = 3
                    abstract fun more(): String
                }
                inline fun make(crossinline f: () -> String): Base = object : Base() { override fun more() = f() }
                fun Base.found() = javaClass.methods.filter { m ->
                    m.isAnnotationPresent(Get::class.java) || m.parameterAnnotations.any { it.isNotEmpty() }
                }.map { it.name }.sorted()
                fun result() = make { "<<a|b>>" }.let { it.more() + it.found() }
                """
            )
        val app = build(a)
        app.compilePatch(b, options = arrayOf(UNIVERSAL))
        assertEquals("b[getThree, one, two]", app.run(app.host, patched = true))
    }

    @Test
    fun `an update next to a function that gets one from somewhere else`() {
        val (a, b) =
            versions(
                """
                $START
                fun show(a: Api = $OBJECT) = a.path()
                inline fun api(): Api = $OBJECT
                fun one() = show()
                fun two() = api().path()
                fun result() = one() + two() + "<<1|2>>"
                """
            )
        val app = build(a)
        app.compilePatch(b, options = arrayOf(UNIVERSAL))
        assertEquals("xx2", app.run(app.host, patched = true))
    }

    private val modules =
        """
        // MODULE: core
        $START
        open class Base
        <<|class New : Base()>>
        inline fun api(): Api = $OBJECT
        // MODULE: app(core)
        fun one() = api().path()
        """

    @Test
    fun `an object from an inline function of another module`() {
        val (a, b) = versions("$modules\nfun result() = one() + \"<<1|2>>\"")
        assertUpdateMatchesNative(a, b, isUniversal = true)
        val (c, d) = versions("$modules\nfun result() = api().path() + \"<<1|2>>\"")
        assertContains(refusal(c, d), "@Get")
    }

    /** `x::class` of an unchanged function has to run from the update, for the new class. */
    @Test
    fun `a function that has to come along because of a class of another module`() {
        val (a, b) =
            versions(
                """
                $modules
                fun look(x: Base): Api =
                    object : Api { @Get("x") override fun load() = "" + (x::class == Base::class) }
                fun result() = look(<<Base()|New()>>).path()
                """
            )
        assertContains(refusal(a, b), "@Get")
    }

    @Test
    fun `hot reload of one file still asks for a new build`() {
        if (Compiler.hasOtherPlugin) return
        val other = "\n// FILE: Other.kt\n${START.trimIndent()}\nfun api(): Api = $OBJECT"
        // so that the first file ends in the same way with and without the other one
        val end = "\n// FILE: End.kt\nconst val END = 1"
        val app = build("fun value() = 1$other$end")
        val cache = File(app.host.parentFile, "cache").apply { mkdirs() }
        fun compare(code: String, vararg options: Pair<String, String>): List<String> {
            app.compile(
                File(cache, "classes"),
                "manifest" to app.manifest.path,
                "mode" to "dev",
                "comparison" to cache.path,
                "contents" to File(cache, "contents").apply { writeText("") }.path,
                "out" to app.patch.path,
                "report" to File(cache, "report").path,
                *options,
                source = code,
            )
            return app.patch.readText(Charsets.ISO_8859_1).lines().filter { it.startsWith("A ") }
        }
        val before = compare("fun value() = 2$other$end")
        assertEquals(1, before.size)
        assertTrue(File(cache, "classes.src/Other.kt").delete())
        assertEquals(before, compare("fun value() = 3$end", "subset" to app.host.path))
        assertTrue(File(cache, "merged").exists())
    }

    private companion object {
        val UNIVERSAL = "universal" to "embed :app/desktop"
        const val OBJECT = "object : Api { @Get(\"x\") override fun load() = \"l\" }"
        const val START =
            """
            annotation class Get(val path: String)
            interface Api { fun load(): String }
            fun Api.path(): String =
                javaClass.methods.first { it.name == "load" }.getAnnotation(Get::class.java)?.path ?: "none"
            """
    }
}
