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

    /** Its place in the other file says nothing about this one. */
    @Test
    fun `a default value from another file fails in the line with the call`() {
        for (inline in listOf("", "inline")) {
            val app = { start: String ->
                """
                fun total(n: Int): Int =
                    $start +
                        share(n)
                fun result(): String =
                    try {
                        "" + total(0)
                    } catch (e: ArithmeticException) {
                        at.quickme.overdub.Overdub.describeFailure(e)
                    }
                // FILE: Shares.kt
                ${"\n".repeat(40)}
                $inline fun share(n: Int, part: Int = 100 / n): Int = part
                """
            }
            val build = Build(app("0"))
            build.compileHost()
            build.compilePatch(app("1"))
            val line = Build.HEADER.count { it == '\n' } + 3
            assertContains(
                build.run(build.host, patched = true),
                "    in sample/total (App.kt:$line)\n",
            )
        }
    }

    /** In a normal update that is refused, because the file has already started. */
    @Test
    fun `a full update reads a volatile property before its start value`() {
        val app = { mark: String ->
            """
            fun compute(): String = "<" + state + ">"
            $mark var state: String? = compute()
            fun result(): String = "$mark" + state
            """
        }
        val build = Build(app(""))
        build.compileHost()
        build.compilePatch(app("@Volatile"), full = true)
        assertEquals("@Volatile<null>", build.run(build.host, patched = true))
    }

    /** The app would run its old start as well, with the functions of the update. */
    @Test
    fun `a full update of an app whose start has an effect is refused`() {
        val app = { text: String, next: String ->
            """
            object Calls { var n = 0; fun next(): Int = $next }
            val first = Calls.next()
            fun result(): String = "$text" + first + Calls.n
            """
        }
        for (old in listOf("++n", "1")) for (new in listOf("++n", "1")) {
            val build = Build(app("a", old))
            build.compileHost()
            val harmless = old == "1" && new == "1"
            val message = build.compilePatch(app("b", new), full = true, expectSuccess = harmless)
            if (harmless) assertEquals("b10", build.run(build.host, patched = true))
            else assertContains(message, "the start value of first has an effect")
        }
    }

    /** The app has an empty function in its place then. */
    @Test
    fun `a full update replaces the init block of an object`() {
        val app = { text: String ->
            """
            object Calls { var n = 0 }
            object Start { init { Calls.n++ }; fun text() = "$text" }
            fun result(): String = Start.text() + Calls.n
            """
        }
        val build = Build(app("a"))
        build.compileHost()
        build.compilePatch(app("b"), full = true)
        assertEquals("b1", build.run(build.host, patched = true))
    }
}
