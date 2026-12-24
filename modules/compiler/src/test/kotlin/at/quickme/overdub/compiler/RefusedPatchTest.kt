package at.quickme.overdub.compiler

import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertContains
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
