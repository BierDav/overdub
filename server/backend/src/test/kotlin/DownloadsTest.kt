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
    private val downloads = Downloads(most = 100)
    private val loads = AtomicInteger()

    private suspend fun use(name: String, size: Int, send: suspend (ByteArray) -> Unit = {}) {
        val load = suspend {
            loads.incrementAndGet()
            ByteArray(size)
        }
        downloads.use(name, size.toLong(), load, send)
    }

    @Test
    fun `a file is in memory once for all who load it, and only as long`() = runBlocking {
        val seen = Collections.synchronizedList(ArrayList<ByteArray>())
        val end = CompletableDeferred<Unit>()
        val devices =
            List(50) {
                launch {
                    use("a", 90) {
                        seen += it
                        end.await()
                    }
                }
            }
        withTimeout(10.seconds) { while (seen.size < devices.size) delay(1.milliseconds) }
        for (file in seen) assertSame(seen.first(), file)
        assertEquals(1, loads.get())
        // no other one next to it, or the memory would be full
        assertEquals(503, assertFailsWith<Refused> { use("b", 20) }.status)
        use("c", 10)
        end.complete(Unit)
        devices.joinAll()
        use("b", 200)
        use("a", 90)
        assertEquals(4, loads.get())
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
    }
}
