package at.quickme.overdub.compiler

import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.jupiter.api.Test

/** What an update says about its code that the result of the code does not show. */
class UpdateFormatTest {
    /**
     * Fields of the app are read and written by the app, with the meaning that they have there. So
     * a field that has just become `@Volatile` has to move to the update.
     */
    @Test
    fun `a field that becomes volatile is one in the update`() {
        val app = { mark: String ->
            """
            class Flag { $mark var on = false; @Volatile var count = 0L }
            object Settings { $mark var name = "a" }
            // the field of an object moves alone, into a cell that the function for it makes
            fun cells() = at.quickme.overdub.Overdub.active!!.run {
                classes.map { it.qn + it.volatile.size } + fns.count { at.quickme.overdub.op.Op.CEL in it.code }
            }
            fun result(): String { val f = Flag(); f.on = true; f.count++; Settings.name += "b"; return "" + f.on + f.count + Settings.name + cells() }
            """
        }
        val build = Build(app(""))
        build.compileHost()
        build.compilePatch(app("@Volatile"))
        assertEquals(
            "true1ab[sample.Flag2, 1]",
            build.run(build.host, patched = true),
        )
    }

    /** The lines are those of the file, also behind an inline function from somewhere else. */
    @Test
    fun `a failure in an update names the file and the line`() {
        val app = { start: String ->
            """
            class Cart(val prices: List<Int>)
            inline fun <T> checked(block: () -> T): T {
                return block()
            }
            fun total(cart: Cart): Int {
                var sum = $start
                for (price in cart.prices) {
                    checked {
                        sum += 100 /
                            price
                    }
                }
                return sum
            }
            fun result(): String =
                try {
                    "" + total(Cart(listOf(1, 0)))
                } catch (e: ArithmeticException) {
                    at.quickme.overdub.Overdub.describeFailure(e)
                }
            """
        }
        val build = Build(app("0"))
        build.compileHost()
        build.compilePatch(app("1"))
        val lines = build.run(build.host, patched = true).lines()
        val first = Build.HEADER.count { it == '\n' }
        assertEquals("java.lang.ArithmeticException", lines[0])
        assertEquals("    in sample/total (App.kt:${first + 9})", lines[1])
        // the check at the start of the function in the app
        assertContains(lines[2], "    at sample.AppKt.total(App.kt:")
        assertFalse(lines.any { "Interp" in it }, lines.joinToString("\n"))
    }
}
