package at.quickme.overdub.server

import at.quickme.overdub.Overdub
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeInt
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** What the server does when something is wrong around it, or too large. */
internal class ServerTest : TestServer() {
    @Test
    fun `without a connection to the database it soon says that it is not healthy`() = test {
        assertEquals("ok", get("/health").bodyAsText())
        coroutineScope {
            val end = CountDownLatch(1)
            val busy = List(10) { async { db.use { end.await() } } }
            delay(500.milliseconds)
            try {
                val (answer, time) = measureTimedValue { get("/health") }
                assertEquals(HttpStatusCode.ServiceUnavailable, answer.status)
                assertEquals("no database", answer.bodyAsText())
                assertTrue(time < 10.seconds, "it took $time")
            } finally {
                end.countDown()
            }
            busy.awaitAll()
        }
        assertEquals(HttpStatusCode.OK, get("/health").status)
        db.close()
        assertEquals(HttpStatusCode.ServiceUnavailable, get("/health").status)
    }

    @Test
    fun `whoever waits for the database does not stop the others`() = test {
        connect()
        coroutineScope {
            val end = CountDownLatch(1)
            val busy = List(10) { async { db.use { end.await() } } }
            delay(500.milliseconds)
            val report = "check-in 1\nid ${"0".repeat(32)}\nplatform android"
            val devices = List(200) { async { post("/shop/$BUILD/check-in", report).status } }
            delay(500.milliseconds)
            try {
                val time = measureTime {
                    assertEquals(HttpStatusCode.OK, get("/for-tests.txt").status)
                    assertEquals(HttpStatusCode.ServiceUnavailable, get("/health").status)
                }
                assertTrue(time < 5.seconds, "it took $time")
            } finally {
                end.countDown()
            }
            busy.awaitAll()
            assertEquals(setOf(HttpStatusCode.OK), devices.awaitAll().toSet())
        }
    }

    @Test
    fun `the loops go on after any error`() = testApplication {
        val again = CompletableDeferred<Unit>()
        var runs = 0
        application {
            every(1.milliseconds, "fail") {
                when (runs++) {
                    0 -> throw StackOverflowError()
                    1 -> withTimeout(1.milliseconds) { awaitCancellation() }
                    else -> again.complete(Unit)
                }
            }
        }
        startApplication()
        withTimeout(5.seconds) { again.await() }
    }

    @Test
    fun `nobody sends more than some lines to the console's side, signed in or not`() = test {
        val large = """{"name": "${"a".repeat(100_000)}"}"""
        val answer = send("POST", "/auth/token", large)
        assertEquals(HttpStatusCode.PayloadTooLarge, answer.status)
        assertContains(answer.bodyAsText(), "That is too large.")
        connect()
        assertEquals(
            HttpStatusCode.PayloadTooLarge,
            send("POST", "/apps/shop/tokens", large).status,
        )
        val id = publish().let { rollout().id }
        assertEquals(
            HttpStatusCode.PayloadTooLarge,
            send("POST", "/rollouts/$id/resume", large).status,
        )
    }

    @Test
    fun `an upload that is cut off, empty or too large changes nothing`() = test {
        connect()
        fun number(n: Int) = ByteBuffer.allocate(4).putInt(n).array()
        suspend fun refused(status: Int, text: String, body: ByteArray) {
            val answer = upload(body)
            assertEquals(status, answer.status.value)
            assertContains(answer.bodyAsText(), text)
        }
        val content = signed(BUILD, 5)
        val file = number(content.size) + content
        refused(400, "damaged", number(1) + file.copyOf(file.size - 1))
        refused(400, "damaged", number(1) + file + byteArrayOf(0, 0))
        refused(400, "damaged", number(1) + number(-1) + content)
        // the end is just between two files
        refused(400, "damaged", number(2) + file)
        refused(400, "damaged", number(1) + file + file)
        refused(400, "damaged", number(0))
        refused(400, "damaged", ByteArray(0))
        refused(413, "too large", number(1) + number(64 * 1024 * 1024 + 1) + content)
        assertEquals(HttpStatusCode.OK, publish(listOf(content)).status)
    }

    @Test
    fun `an upload takes only the memory of what has arrived`() = runBlocking {
        assertFailsWith<EOFException> { arriving(ByteReadChannel(ByteArray(4)), Int.MAX_VALUE) }
        for (size in listOf(1, 65_536, 65_537, 300_000)) {
            val file = Random.nextBytes(size)
            assertContentEquals(file, arriving(ByteReadChannel(file + 1), size))
        }
    }

    @Test
    fun `a third upload waits until one of the others is done`() = test {
        connect()
        val token = token()
        coroutineScope {
            val bodies = List(2) { ByteChannel(autoFlush = true) }
            val others = bodies.map { async { upload(it, token).status } }
            bodies.forEach { it.writeInt(1) }
            delay(500.milliseconds)
            val third = async { publish(listOf(signed(BUILD, 5)), token).status }
            delay(500.milliseconds)
            assertFalse(third.isCompleted)
            bodies[0].flushAndClose()
            assertEquals(HttpStatusCode.OK, withTimeout(10.seconds) { third.await() })
            bodies[1].flushAndClose()
            assertEquals(List(2) { HttpStatusCode.BadRequest }, others.awaitAll())
        }
    }

    @Test
    fun `a slow device has its place until it has the file or goes away`() =
        test {
            connect()
            // more than what Ktor takes at once
            val file = signed(BUILD, 5, Overdub.nothing(BUILD) + Random.nextBytes(5_000_000))
            assertEquals(HttpStatusCode.OK, publish(listOf(file)).status)
            val path = "/shop/$BUILD/${checkIn(1)}"
            val downloads = rollouts.downloads
            suspend fun wait(what: String, isSo: () -> Boolean) =
                assertNotNull(
                    withTimeoutOrNull(20.seconds) {
                        while (!isSo()) delay(20.milliseconds)
                        true
                    },
                    "$what: ${downloads.used} bytes",
                )

            val real =
                embeddedServer(Netty, configure = { listen("127.0.0.1", 0) }) {
                        overdub(settings, auth, apps, rollouts, actions)
                    }
                    .start()
            try {
                val port = real.engine.resolvedConnectors().single().port
                fun load() =
                    Socket().apply {
                        receiveBufferSize = 4096
                        connect(InetSocketAddress("127.0.0.1", port))
                        getOutputStream()
                            .write(
                                "GET $path HTTP/1.1\r\nHost: x\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n"
                                    .toByteArray()
                            )
                    }
                load().use { slow ->
                    wait("it loads") { downloads.used > 0 }
                    delay(1.seconds)
                    assertTrue(downloads.used > file.size, "${downloads.used} bytes")
                    val answer = withContext(Dispatchers.IO) { slow.getInputStream().readBytes() }
                    assertContentEquals(file, answer.takeLast(file.size).toByteArray())
                }
                wait("it has the file") { downloads.used == 0L }
                load().use {
                    wait("another loads") { downloads.used > 0 }
                    delay(1.seconds)
                }
                wait("it went away") { downloads.used == 0L }
            } finally {
                real.stop(0, 100)
            }

            downloads.use("another", Long.MAX_VALUE / 2, { file }) {
                val answer = get(path)
                assertEquals(HttpStatusCode.ServiceUnavailable, answer.status)
                assertEquals("60", answer.headers["Retry-After"])
            }
            assertContentEquals(file, get(path).readRawBytes())
        }

    @Test
    fun `nothing that arrives is unpacked, because it can become very large`() = test {
        connect()
        fun packed(body: ByteArray) =
            ByteArrayOutputStream()
                .also { out -> GZIPOutputStream(out).use { it.write(body) } }
                .toByteArray()
        val report = "check-in 1\nid ${"0".repeat(32)}\nplatform android"
        val file = signed(BUILD, 5)
        val upload = ByteBuffer.allocate(8 + file.size).putInt(1).putInt(file.size).put(file)
        val json = "Content-Type" to "application/json"
        val gzip = "Content-Encoding" to "gzip"
        val answers =
            listOf(
                post(
                    "/api/auth/token",
                    packed("""{"name": "admin-token"}""".toByteArray()),
                    json,
                    gzip,
                ),
                post("/shop/$BUILD/check-in", packed(report.toByteArray()), gzip),
                upload(packed(upload.array()), encoding = "gzip"),
            )
        assertEquals(List(3) { HttpStatusCode.BadRequest }, answers.map { it.status })
    }

    @Test
    fun `a monitor may ask for the head of a page`() = test {
        assertEquals(HttpStatusCode.OK, get("/for-tests.txt").status)
        val answer = head("/for-tests.txt")
        assertEquals(HttpStatusCode.OK, answer.status)
        assertEquals("", answer.bodyAsText())
    }
}
