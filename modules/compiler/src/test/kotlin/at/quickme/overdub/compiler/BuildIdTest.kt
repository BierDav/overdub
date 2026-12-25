package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.parts.Manifest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Two installed apps that are not the same must have different IDs, or one takes the other's
 * updates.
 */
class BuildIdTest {
    private fun ids(source: String) =
        Modules(source)
            .apply { compileHost() }
            .manifests()
            .mapValues { (_, text) ->
                Manifest(text.lines()).hostId
            }

    @Test
    fun `a default value that only Java code uses`() {
        fun app(label: String) =
            """
            // MODULE: core
            @JvmOverloads fun label(x: String = "$label") = x
            // MODULE: app(core)
            fun result() = Show.all()
            // FILE: sample/Show.java
            package sample;
            public class Show { public static String all() { return CoreKt.label(); } }
            """
        val (old, new) = listOf(ids(app("old")), ids(app("new")))
        assertNotEquals(old["core"], new["core"])
        assertNotEquals(old["app"], new["app"])
    }

    /** Somebody outside can call it, such as an Android app module. */
    @Test
    fun `a default value that nobody uses in an app of one module`() {
        fun id(label: String) =
            Build("fun label(x: String = \"$label\") = x\nfun result() = \"\"").run {
                compileHost()
                Manifest(manifestLines()).hostId
            }
        assertNotEquals(id("old"), id("new"))
    }

    /** Also a kind of line that somebody adds later. */
    @Test
    fun `the ID covers every line of a manifest`() {
        val source =
            """
            // MODULE: core
            @JvmOverloads fun label(x: String = "old") = x
            internal const val COUNT = 1
            open class Base(val name: String) { open fun show() = name }
            object Names { val all = listOf("a"); init { println(all) } }
            // MODULE: app(core)
            @Composable fun App(n: Int) { remember { n }; App(n + 1) }
            class Own : Base("own") { override fun show() = super.show() + label() }
            fun result() = Own().show() + Names.all
            """
        val kinds = HashSet<String>()
        for ((name, text) in Modules(source).apply { compileHost() }.manifests()) {
            val lines = text.trimEnd().lines()
            val id = Manifest(lines).hostId
            val rest = lines.filter { !it.startsWith("H\t") }
            assertEquals(lines.size - 1, rest.size)
            assertEquals(id, Manifest.idOf(rest), name)
            for ((kind, some) in rest.withIndex().groupBy { it.value.substringBefore('\t') }) {
                kinds.add(kind)
                val i = some.first().index
                val other = rest.toMutableList().also { it[i] += "?" }
                assertNotEquals(id, Manifest.idOf(other), "a line '$kind' in $name")
            }
        }
        // so that the example above does not lose one without anybody noticing
        assertContains(
            kinds.sorted().joinToString(""),
            Regex("A.*C.*D.*F.*N.*O.*P.*S.*V.*a.*j.*k.*m"),
        )
    }
}
