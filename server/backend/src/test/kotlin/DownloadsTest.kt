package at.quickme.overdub.server

import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class DownloadsTest {
    private val downloads = Downloads(most = 100 * MIB)
    private val loads = AtomicInteger()

    private suspend fun use(name: String, mib: Int, send: suspend (ByteArray) -> Unit = {}) {
        val load = suspend {
            loads.incrementAndGet()
            ByteArray(1)
        }
        downloads.use(name, mib * MIB, load, send)
    }

    @Test
    fun `a file is in memory once for all who load it, and only as long`() = runBlocking {
        val seen = Collections.synchronizedList(ArrayList<ByteArray>())
        val end = CompletableDeferred<Unit>()
        // 10 for the file, and 2.25 for each of them
        val devices =
            List(40) {
                launch {
                    use("a", 10) {
                        seen += it
                        end.await()
                    }
                }
            }
        withTimeout(10.seconds) { while (seen.size < devices.size) delay(1.milliseconds) }
        for (file in seen) assertSame(seen.first(), file)
        assertEquals(1, loads.get())
        assertEquals(503, assertFailsWith<Refused> { use("a", 10) }.status)
        assertEquals(503, assertFailsWith<Refused> { use("b", 1) }.status)
        end.complete(Unit)
        devices.joinAll()
        assertEquals(0, downloads.used)
        // nobody else is there, so it may be larger than what all together may take
        use("b", 200)
        use("a", 10)
        assertEquals(3, loads.get())
        assertEquals(0, downloads.used)
    }

    /** Whoever has published the large ones can also load them, as slowly as they like. */
    @Test
    fun `a withdrawal arrives while others take all the room`() = runBlocking {
        val end = CompletableDeferred<Unit>()
        val slow = List(4) { launch { use("large $it", 20) { end.await() } } }
        withTimeout(10.seconds) { while (downloads.used < 89 * MIB) delay(1.milliseconds) }
        // exactly what is left, together with the 2.25 for the device
        val rest = launch {
            downloads.use("rest", 35 * MIB / 4, { ByteArray(1) }) { end.await() }
        }
        withTimeout(10.seconds) { while (downloads.used < 100 * MIB) delay(1.milliseconds) }
        assertEquals(503, assertFailsWith<Refused> { use("repair", 20) }.status)
        var got = 0
        repeat(20) { downloads.use("withdrawal", 200, { ByteArray(200) }) { got += it.size } }
        assertEquals(4_000, got)
        end.complete(Unit)
        (slow + rest).joinAll()
        assertEquals(0, downloads.used)
    }

    @Test
    fun `whoever asked first may go away while it loads`() = runBlocking {
        val loaded = CompletableDeferred<ByteArray>()
        val first = launch { downloads.use("a", 1, { loaded.await() }) {} }
        delay(100.milliseconds)
        val second = async {
            var got: ByteArray? = null
            downloads.use("a", 1, { error("it loads already") }) { got = it }
            got
        }
        delay(100.milliseconds)
        first.cancelAndJoin()
        val file = ByteArray(1)
        loaded.complete(file)
        assertSame(file, second.await())
        assertEquals(0, downloads.used)
    }

    private companion object {
        const val MIB = 1024L * 1024
    }
}
