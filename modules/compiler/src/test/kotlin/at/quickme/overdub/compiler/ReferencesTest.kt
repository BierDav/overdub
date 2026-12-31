package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** References such as `this::onEvent` that are in the update and in code that it does not change. */
class ReferencesTest {
    private fun report(old: String, new: String): String {
        fun app(mark: String) = "class Bus { val all = ArrayList<() -> Unit>() }\n$mark"
        val app = Build(app(old))
        app.compileHost()
        return app.compilePatch(app(new))
    }

    private fun screen(start: String, stop: String) =
        """
        class Screen(val bus: Bus) {
            fun on() {}
            fun start(): String { bus.all.add(this::on); return "$start" }
            fun stop(): String {
                bus.all.remove(this::on)
                return "$stop"
            }
        }
        fun result() = Screen(Bus()).run { start() + stop() + bus.all.size }
        """

    @Test
    fun `a listener that only one side changes gives a warning`() {
        val text = "is not equal to the one at"
        val removed = report(screen("a", "b"), screen("a", "c"))
        assertContains(removed, "warning: App.kt:12: the reference to on $text App.kt:10, which")
        val added = report(screen("a", "b"), screen("c", "b"))
        assertContains(added, "warning: App.kt:10: the reference to on $text App.kt:12, which")
    }

    @Test
    fun `both sides in the update or in the installed app are equal`() {
        assertFalse("not equal" in report(screen("a", "b"), screen("c", "d")))
        val other = "\nfun other() = "
        assertFalse(
            "not equal" in report(screen("a", "b") + "$other 1", screen("a", "b") + "$other 2")
        )
    }

    @Test
    fun `a reference that nobody compares is only a note`() {
        fun app(mark: String) =
            """
            fun click() {}
            fun button(onClick: () -> Unit): String { onClick(); return "b" }
            fun one() = button(::click)
            fun two() = button(::click) + "$mark"
            fun result() = one() + two()
            """
        val report = report(app("a"), app("b"))
        assertContains(report, "note: App.kt:11: the reference to click is not equal")
        assertFalse("warning" in report, report)
    }

    /** `by` gives the delegate a reference to the property in each accessor. */
    @Test
    fun `a delegated property is no reference of the app`() {
        fun app(mark: String) =
            """
            class Model { var name by kotlin.properties.Delegates.observable("a") { _, _, _ -> } }
            fun result() = Model().run { name = "$mark"; name }
            """
        assertFalse("not equal" in report(app("a"), app("b")))
    }
}
