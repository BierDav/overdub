package at.quickme.overdub.server

import at.quickme.overdub.Overdub
import at.quickme.overdub.console.App
import io.ktor.client.statement.bodyAsText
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

    /** Many of them would keep the owner from ending a stolen key. */
    @Test
    fun `an upload loses its place with its token`() = test {
        val app = connect()
        val token = token()
        val id = ask<App>("GET", "/apps/${app.id}").tokens.single().id
        val mine = token()
        coroutineScope {
            val bodies = List(2) { ByteChannel(autoFlush = true) }
            val others = bodies.map { async { upload(it, token).status } }
            bodies.forEach { it.writeInt(1) }
            delay(500.milliseconds)
            val waiting = async { publish(listOf(signed(BUILD, 5)), token).status }
            delay(500.milliseconds)
            send("DELETE", "/apps/${app.id}/tokens/$id")
            bodies.forEach { it.flushAndClose() }
            assertEquals(HttpStatusCode.Unauthorized, withTimeout(10.seconds) { waiting.await() })
            others.awaitAll()
        }
        assertEquals(HttpStatusCode.OK, publish(listOf(signed(BUILD, 5)), mine).status)
    }

    @Test
    fun `a device has its place until it has the whole file or is gone`() = test {
        connect()
        val downloads = rollouts.downloads
        suspend fun wait(bytes: Long, what: String) =
            assertNotNull(
                withTimeoutOrNull(20.seconds) {
                    while (downloads.used != bytes) delay(5.milliseconds)
                    true
                },
                "$what: ${downloads.used} bytes are reserved, not $bytes",
            )
        suspend fun hold(bytes: Long, what: String) {
            wait(bytes, what)
            delay(300.milliseconds)
            assertEquals(bytes, downloads.used, what)
        }

        val real =
            embeddedServer(
                    Netty,
                    configure = {
                        listen("127.0.0.1", 0)
                        responseWriteTimeoutSeconds = 5
                    },
                ) {
                    overdub(settings, auth, apps, rollouts, tracks, signing, actions)
                }
                .start()
        try {
            val port = real.engine.resolvedConnectors().single().port
            fun Socket.ask(path: String, times: Int = 1) = apply {
                receiveBufferSize = 4096
                connect(InetSocketAddress("127.0.0.1", port))
                val request = "GET $path HTTP/1.1\r\nHost: x\r\nAccept-Encoding: gzip\r\n\r\n"
                getOutputStream().write(request.repeat(times).toByteArray())
            }
            suspend fun Socket.read(file: ByteArray, from: Int = 0, to: Int = file.size) =
                withContext(Dispatchers.IO) {
                    var head = if (from == 0) "" else "\r\n\r\n"
                    while (!head.endsWith("\r\n\r\n")) head += getInputStream().read().toChar()
                    assertContentEquals(
                        file.copyOfRange(from, to),
                        getInputStream().readNBytes(to - from),
                    )
                }

            val silent = ArrayList<Triple<String, ByteArray, Long>>()
            // Ktor and Netty take up to 1.8 MB before they wait for the device
            for ((i, size) in listOf(900_000, 1_850_000, 5_000_000).withIndex()) {
                val file =
                    signed(BUILD, 10L + i * 10, Overdub.nothing(BUILD) + Random.nextBytes(size))
                assertEquals(HttpStatusCode.OK, publish(listOf(file)).status)
                val path = "/shop/$BUILD/${checkIn(i)}"
                val place = minOf(file.size.toLong(), Downloads.CHANNEL) + Downloads.CONNECTION
                val one = file.size + place

                Socket().ask(path).use {
                    hold(one, "$size bytes, nothing read")
                    it.read(file, to = PART)
                    hold(one, "$size bytes, a part read")
                    it.read(file, from = PART)
                    wait(0, "$size bytes, all read")
                }
                Socket().ask(path, times = 2).use {
                    hold(one + place, "$size bytes for two requests of one device")
                    it.read(file)
                    hold(one, "$size bytes, the first of two read")
                    it.read(file)
                    wait(0, "$size bytes, both read")
                }
                Socket().ask(path).use {
                    it.read(file, to = PART)
                    hold(one, "$size bytes, a part read before it goes away")
                }
                wait(0, "$size bytes, went away")
                Socket().ask(path, times = 2).use { hold(one + place, "$size bytes, two again") }
                wait(0, "$size bytes, went away with two requests")
                silent += Triple(path, file, one)
            }
            val sockets = silent.map { (path, file) ->
                Socket().ask(path).also { it.read(file, to = PART) }
            }
            hold(silent.sumOf { it.third }, "a part read before they are silent")
            wait(0, "silent for too long")
            sockets.forEach { it.close() }
        } finally {
            real.stop(0, 100)
        }
    }

    @Test
    fun `too many downloads are asked to come back later`() = test {
        connect()
        // a name of 70,000 characters, whose length has three bytes
        val name = "f0a204" + "61".repeat(70_000)
        val large = UPDATE.replace("05312e342e30", name).hexToByteArray()
        publish(listOf(signed(BUILD, 5, large)))
        val path = "/shop/$BUILD/${checkIn(1)}"
        number += 10
        withdraw()
        val end = "/shop/$BUILD/${checkIn(1)}"
        rollouts.downloads.use("another", Long.MAX_VALUE / 2, { ByteArray(0) }) {
            val answer = get(path)
            assertEquals(HttpStatusCode.ServiceUnavailable, answer.status)
            assertEquals("60", answer.headers["Retry-After"])
            assertEquals(HttpStatusCode.OK, get(end).status, "a withdrawal has to arrive")
        }
        assertEquals(HttpStatusCode.OK, get(path).status)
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

    private companion object {
        const val PART = 128 * 1024
    }
}
