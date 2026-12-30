package at.quickme.overdub

import at.quickme.overdub.op.Op
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Objects that exist only in an update start like those of the app. */
@OptIn(OverdubCompilerApi::class)
class StaticTest {
    /** Its only function is what the initializer of the object calls. */
    private class App(val start: () -> Unit) : OverdubHost() {
        override val hostId = "host"
        override val nFns = 1

        override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = start()

        override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int) = start()
    }

    /** Reads an object whose initializer calls [start]. */
    private fun read(start: () -> Unit): () -> Any? {
        fun function(name: String, vararg code: Int) =
            Fn(name, ByteArray(0), 0, 1, false, code, IntArray(0), false)
        val init = function("init Settings", Op.CALN, 0, 0, Op.LDS, 0, 0, Op.NOP, Op.RTO, 0)
        val read = function("read", Op.GST, 0, 0, Op.RTO, 0)
        val module =
            Module(
                "",
                "",
                arrayOf("value"),
                LongArray(0),
                arrayOf(init, read),
                emptyArray(),
                4,
                intArrayOf(0),
                IntArray(0),
                App(start),
                0,
                1,
                2,
                3,
            )
        module.link()
        return { Interp.invoke(read) }
    }

    @Test
    fun anInitializerRunsOnce() {
        var starts = 0
        val read = read { starts++ }
        assertEquals(0, starts)
        repeat(2) { assertEquals("value", read()) }
        assertEquals(1, starts)
    }

    /** It is an [Error] both times. A `catch` for an [Exception] in the app must not see it. */
    @Test
    fun anInitializerThatFailedDoesNotRunAgain() {
        var starts = 0
        val problem = IllegalStateException("no")
        val read = read {
            starts++
            throw problem
        }
        assertSame<Throwable?>(problem, assertFailsWith<Error> { read() }.cause)
        assertTrue("Settings" in assertFailsWith<Error> { read() }.message.orEmpty())
        assertEquals(1, starts)
    }

    @Test
    fun anErrorOfAnInitializerStaysAsItIs() {
        val problem = NotImplementedError("no")
        val read = read { throw problem }
        assertSame<Throwable>(problem, assertFailsWith<Error> { read() })
    }
}
