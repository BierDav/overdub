package at.quickme.overdub

import at.quickme.overdub.op.Op
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class RangeLoopTest {
    @Test
    fun inclusiveRangesStopBeforeOverflowInBothDirections() {
        // FnGen.forLoop copies the counter at the head and tests before stepping at the tail.
        val head = intArrayOf(Op.MOVP, 3, 0)
        val tail = intArrayOf(Op.JEQ, 0, 1, 13, Op.LADD, 0, 0, 2, Op.JMP, 0)
        val code = head + tail + intArrayOf(Op.RTP, 3)
        for (step in listOf(1L, -1L)) {
            val end = if (step > 0) Long.MAX_VALUE else Long.MIN_VALUE
            val p = longArrayOf(end - step, end, step, 0)
            assertEquals(head.size, Interp.jumpIfEqual(code, head.size, p))
            assertContentEquals(longArrayOf(end, end, step, end), p)
            assertEquals(13, Interp.jumpIfEqual(code, head.size, p))
            assertContentEquals(longArrayOf(end, end, step, end), p)
        }
    }

    @Test
    fun unrelatedAddsUseTheirOwnOperandsAndJumpTarget() {
        val code = intArrayOf(Op.JEQ, 0, 1, 10, Op.LADD, 2, 1, 2, Op.JMP, 10, Op.RTP, 2)
        val p = longArrayOf(0, Long.MAX_VALUE, 1)
        assertEquals(10, Interp.jumpIfEqual(code, 0, p))
        assertContentEquals(longArrayOf(0, Long.MAX_VALUE, Long.MIN_VALUE), p)

        // Neither a different operation nor an add without a jump is part of the range tail.
        code[8] = Op.RTP
        assertEquals(4, Interp.jumpIfEqual(code, 0, p))
        code[4] = Op.ADD
        code[8] = Op.JMP
        assertEquals(4, Interp.jumpIfEqual(code, 0, p))
        assertContentEquals(longArrayOf(0, Long.MAX_VALUE, Long.MIN_VALUE), p)
    }
}
