package at.quickme.overdub.dev

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class OutcomeTest {
    /** The next question has the hash of the update, which would say that it is on the screen. */
    @Test
    fun `every outcome goes first, also after the connection was lost`() = runBlocking {
        var lost = 1
        FakeHost { if (it.startsWith("result/") && lost-- > 0) null else "" }
            .use { host ->
                val computer = Computer(host.key)
                try {
                    val crash = outcome("app", 7, DevPhase.RESTORED, "Oops\n    in Screen")
                    val later = outcome("app", 5, DevPhase.BASE_RESTORED, "")
                    computer.report(crash)
                    computer.report(later)
                    assertNull(computer.updateAfter("app", 7), "the connection has ended")
                    repeat(2) { assertEquals(0, computer.updateAfter("app", 7)?.size) }
                    assertEquals(
                        listOf(crash, crash, later, "app\n7", "app\n7"),
                        host.questions.toList(),
                    )
                    assertEquals("result/1\napp\n7\nrestored\nOops\n    in Screen", crash)
                } finally {
                    computer.close()
                }
            }
    }

    @Test
    fun `the answer says what the update could not change`() = runBlocking {
        var answer: String? = "Not shown yet: setup."
        FakeHost { if (it.startsWith("result/")) answer else "" }
            .use { host ->
                val computer = Computer(host.key)
                try {
                    computer.updateAfter("app", 0)
                    computer.report(outcome("app", 7, DevPhase.APPLIED, ""))
                    assertEquals(answer, computer.notes())
                    assertNull(computer.notes(), "nothing is left to tell")
                    answer = "" // like an older host
                    computer.report(outcome("app", 8, DevPhase.APPLIED, ""))
                    assertNull(computer.notes())
                    answer = null
                    computer.report(outcome("app", 9, DevPhase.APPLIED, ""))
                    assertNull(computer.notes(), "the connection has ended")
                } finally {
                    computer.close()
                }
            }
    }

    @Test
    fun `a long reason ends with a whole line`() {
        val lines = List(100) { "    in Überschrift$it" }
        val question = outcome("app", 7, DevPhase.CRASHED, lines.joinToString("\n"))
        assertTrue(question.encodeToByteArray().size in 800..900)
        val told = question.lines().drop(4)
        assertEquals(lines.take(told.size), told)
    }

    @Test
    fun `a long line is cut between two letters`() {
        for (shift in 0..1) {
            val reason = "x".repeat(shift) + "ü".repeat(1000)
            val question = outcome("app", 7, DevPhase.REFUSED, reason)
            assertTrue(question.encodeToByteArray().size in 890..900)
            assertTrue(reason.startsWith(question.lines().last()))
        }
    }
}
