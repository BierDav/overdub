package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * References such as `::Handler` to the constructor of a fun interface. The compiler makes the
 * function behind each of them itself. [ReferencesTest] has the others.
 */
class ConstructorReferencesTest {
    /** @param start the text that `start` returns after it adds, [stop] the one after it removes */
    private fun app(start: String, stop: String, init: String = "") =
        """
        val all = ArrayList<Any>()
        fun interface Handler { fun on() }
        fun make(f: (() -> Unit) -> Handler): Any = f
        class Screen { $init }
        fun start(): String { all.add(make(::Handler)); return "$start" }
        fun stop(): String { all.remove(make(::Handler)); return "$stop" }
        fun result(): String { val a = start(); Screen(); return a + stop() + all.size }
        """

    /** @return the report, after the updated app has said [expected] */
    private fun update(a: String, b: String, expected: String): String {
        val build = Build(a)
        build.compileHost()
        val report = build.compilePatch(b)
        assertEquals(expected, build.run(build.host, patched = true), report)
        return report
    }

    @Test
    fun `a listener that one side or both change`() {
        for ((start, stop) in listOf("a" to "c", "c" to "b", "c" to "d")) {
            val report = update(app("a", "b"), app(start, stop), "$start${stop}0")
            assertFalse("not equal" in report, report)
        }
    }

    /** A native build has nothing left here, so the build has to say it. */
    @Test
    fun `a place that no update replaces`() {
        val init = "init { all.remove(make(::Handler)) }"
        val report = update(app("a", "b", init), app("c", "b", init), "cb1")
        assertContains(report, "the reference to Handler is not equal to the one at App.kt:")
    }

    /** `leave` makes an equal one. If `start` came along, its `::Handler` would not equal it. */
    @Test
    fun `a function with one that another module can make stays`() {
        val (a, b) =
            versions(
                """
                // MODULE: core
                val all = ArrayList<Any>()
                fun interface Handler { fun on() }
                fun make(f: (() -> Unit) -> Handler): Any = f
                private fun on() {}
                fun start(more: Boolean) { if (more) all.add(::on); all.add(make(::Handler)) }
                fun stop(): String { all.remove(::on); return "<<b|c>>" + all.size }
                // MODULE: app(core)
                fun leave() { all.remove(make(::Handler)) }
                fun result(): String { start(false); leave(); return stop() }
                """
            )
        val report = assertUpdateMatchesNative(a, b)
        assertContains(report, "the reference to on is not equal to the one at Core.kt:")
    }
}
