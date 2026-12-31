package at.quickme.overdub

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** What an app says to a deployment server. */
class CheckInTest {
    private val directory = kotlin.io.path.createTempDirectory("overdub-check-in").toFile()
    private val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val said = java.util.concurrent.CopyOnWriteArrayList<List<String>>()

    /** The server takes a check-in, but does not answer yet. */
    @Volatile private var hold = java.util.concurrent.CountDownLatch(0)
    private var latest = "check-in 1"
    private var status = 200

    /** The update for this device. */
    private var offer = ""
    private val files = HashMap<String, ByteArray>()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") {
                paths += it.requestURI.path
                val path = it.requestURI.path.substringAfterLast('/')
                val answer =
                    when (path) {
                        "latest" -> latest.toByteArray()
                        "check-in" -> {
                            said += it.requestBody.readBytes().decodeToString().trim().lines()
                            hold.await()
                            offer.toByteArray()
                        }
                        else -> files[path]
                    }
                it.sendResponseHeaders(
                    if (answer == null) 404 else if (path == "check-in") status else 200,
                    if (answer == null || answer.isEmpty()) -1 else answer.size.toLong(),
                )
                if (answer != null) it.responseBody.write(answer)
                it.close()
            }
            start()
        }
    private val address = "http://127.0.0.1:${server.address.port}/shop"
    private val key =
        KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
    private val publicKey =
        Base64.getEncoder().encodeToString(key.public.encoded.takeLast(65).toByteArray())

    private val keys = TrustedKeys(listOf(publicKey))
    private val events = Events()

    @AfterTest
    fun clean() {
        server.stop(0)
        directory.deleteRecursively()
        Overdub.uninstall(force = true)
    }

    private fun start(host: String = "host"): UpdateStore {
        Overdub.uninstall(force = true)
        events.all.clear()
        return UpdateStore(Folder(directory.path), keys, TestHost(host), events).also { it.start() }
    }

    private fun offer(number: Long, payload: Int) {
        val content = Signed.payload(payload)
        val signature =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key.private)
                update(SignedUpdate.signedPart(number, content))
                sign()
            }
        offer = "$number".padStart(32, '0') + ".ovd"
        files[offer] = SignedUpdate(signature, number, content).toByteArray()
    }

    private fun lines(start: String) =
        said.last().filter { it.startsWith("$start ") }.map { it.substringAfter(' ') }

    @Test
    fun `a build with an embedded inventory checks in and receives its exact update`() {
        val host =
            object : TestHost() {
                override val inventory = "u1234567890abcdef\n"
            }
        val app = UpdateStore(Folder(directory.path), keys, host, events)
        app.start()
        offer(42, payload = 2)
        assertTrue(app.finds(address))
        assertEquals(
            listOf(
                "/shop/host/current.ovd",
                "/shop/u1234567890abcdef/latest",
                "/shop/host/check-in",
                "/shop/host/$offer",
            ),
            paths.toList(),
        )
    }

    @Test
    fun `a server that asks learns how the update does`() {
        val first = start()
        assertFalse(first.finds(address, setOf("staff", "Jane Doe")))
        assertEquals("check-in 1", said.last().first())
        assertEquals(listOf("staff"), lines("group"), "a name of a person is no group")
        assertEquals(emptyList(), lines("running"))
        val id = lines("id").single()

        offer(7, payload = 1)
        assertTrue(first.finds(address))
        assertTrue(first.finds(address), "it still waits")
        val next = start()
        assertFalse(next.finds(address))
        assertEquals(listOf("7 new"), lines("running"))
        next.confirm()
        next.finds(address)
        assertEquals(listOf("7 worked"), lines("running"))
        assertEquals(id, lines("id").single())

        start("new version").finds(address)
        assertEquals(id, lines("id").single())
    }

    @Test
    fun `an old version that is still open does not speak for the new one`() {
        val old = start()
        old.signal("opened")
        start("newer").signal("done")
        assertEquals(UpdateEvent.Kind.WARNING, old.check(address, emptySet()).kind)
        assertEquals(emptyList(), said)
        start("newer").check(address, emptySet())
        assertEquals(listOf("- 1 done"), lines("signal"))
    }

    @Test
    fun `a crash is told once, without its message, as soon as the server listens`() {
        // the ID is random, so it can look like a part of the message
        java.io.File(directory, "id").writeText("5678".repeat(8))
        offer(7, payload = 1)
        start().finds(address)
        start()
            .crashed(
                IllegalStateException(
                    "card 1234\nCaused by: card 5678\n  at home 4321",
                    Exception("9"),
                )
            )
        val after = start()
        status = 503
        assertFalse(after.finds(address))
        assertEquals(listOf(UpdateEvent.Kind.WENT_BACK, UpdateEvent.Kind.OFFLINE), events.kinds)
        status = 200
        after.finds(address)
        assertEquals(listOf("7"), lines("failed"))
        assertEquals(listOf("7"), lines("crash"))
        val text = said.last().filter { !it.startsWith("id ") }.joinToString("\n")
        assertContains(
            text,
            "java.lang.IllegalStateException\n    at at.quickme.overdub.CheckInTest",
        )
        assertContains(text, "Caused by: java.lang.Exception")
        for (secret in listOf("1234", "5678", "4321", ": 9")) assertFalse(secret in text, text)
        after.finds(address)
        assertEquals(emptyList(), lines("failed") + lines("crash"))
    }

    @Test
    fun `a crash during the check-in is told the next time`() {
        val reports = Reports(Folder(directory.path))
        reports.crash(1, IllegalStateException())
        val sent = checkNotNull(reports.checkIn(null, emptySet()))
        reports.crash(2, IllegalStateException())
        reports.arrived(sent)
        val next = checkNotNull(reports.checkIn(null, emptySet()))
        assertContains(next.text, "crash 2")
        reports.arrived(next)
        assertFalse("crash" in checkNotNull(reports.checkIn(null, emptySet())).text)
    }

    @Test
    fun `a slow check does not swallow that the update works`() {
        offer(1, payload = 1)
        start().finds(address)
        val app = start()
        hold = java.util.concurrent.CountDownLatch(1)
        fun check() = kotlin.concurrent.thread { app.check(address, emptySet()) }
        val first = check()
        while (said.size < 2) Thread.sleep(5)
        app.confirm()
        val second = check()
        while (second.state != Thread.State.WAITING) Thread.sleep(5)
        hold.countDown()
        listOf(first, second).forEach { it.join() }
        assertEquals(listOf("1 worked"), lines("running"))
    }

    /** The server never had a chance to offer one, so "no update" would be wrong. */
    @Test
    fun `an installation that cannot keep its name says so`() {
        java.io.File(directory, "id/file").mkdirs()
        val event = start().check(address, emptySet())
        assertEquals(UpdateEvent.Kind.STORAGE, event.kind)
        assertEquals(event, events.all.last())
        assertEquals(emptyList(), said.toList())
    }

    @Test
    fun `a later server can offer more than this app understands`() {
        latest = "check-in 1 2 compressed"
        offer(7, payload = 1)
        assertTrue(start().finds(address))
        assertEquals("check-in 1", said.last().first())
    }

    @Test
    fun `a login page is no receipt for what the app has told`() {
        val app = start()
        app.signal("checkout-done")
        offer = "<html>Log in</html>"
        assertFalse(app.finds(address))
        assertContains(events.problem.orEmpty(), "is no update")
        offer = ""
        app.finds(address)
        assertEquals(listOf("- 1 checkout-done"), lines("signal"))
        assertEquals(null, events.problem)
    }

    @Test
    fun `signals are counted for the update that runs, and none gets lost`() {
        val shipped = start()
        repeat(2) { shipped.signal("checkout-done") }
        status = 500
        shipped.finds(address)
        assertContains(events.problem.orEmpty(), "500")
        shipped.signal("What is this?")
        assertContains(events.problem.orEmpty(), "no name for a signal")
        status = 200
        offer(7, payload = 1)
        start().finds(address)
        assertEquals(listOf("- 2 checkout-done"), lines("signal"), "also after a restart")
        val updated = start()
        updated.signal("checkout-done")
        updated.finds(address)
        assertEquals(listOf("7 1 checkout-done"), lines("signal"))
        updated.finds(address)
        assertEquals(emptyList(), lines("signal"))
    }

    @Test
    fun `counting never crashes an app whose files are locked`() {
        val store = start()
        // like a locked iPhone: it is there, but nobody can read it
        java.io.File(directory, "memory").mkdirs()
        store.signal("checkout-done")
    }

    @Test
    fun `after an update that takes others back, the app never returns to them`() {
        offer(7, payload = 1)
        start().finds(address)
        start().confirm()
        offer(8L or SignedUpdate.BACK, payload = 2)
        assertTrue(start().finds(address))
        repeat(3) { start() }
        assertEquals(null, Overdub.active, "it hung twice, but update 7 must not come back")
        assertFalse(start().finds(address))
    }

    @Test
    fun `a folder of files learns nothing`() {
        offer(7, payload = 1)
        latest = offer
        assertTrue(start().finds(address, setOf("staff")))
        assertEquals(emptyList(), said)
        assertFalse(directory.list().orEmpty().contains("id"))
    }

    @Test
    fun `a crash names the interpreted functions`() {
        val module =
            Overdub.parse(Signed.payload(1), TestHost()).also { it.fns.first().code[0] = 9_999 }
        val crash = runCatching { Interp.invokeA(module.fns.first(), emptyArray()) }
        val text = CrashTrace.describe(checkNotNull(crash.exceptionOrNull()))
        assertNotEquals("", module.fns.first().name)
        assertContains(text, "\n    in ${module.fns.first().name}\n    at ")
    }

    @Test
    fun `coroutines that a crash cancels do not hide where it was`() {
        val function = Overdub.parse(Signed.payload(1), TestHost()).fns.first()
        val crash = IllegalStateException()
        CrashTrace.leaves(crash, frameOf(function))
        CrashTrace.leaves(CancellationException(), frameOf(function))
        assertContains(CrashTrace.describe(crash), "\n    in ${function.name}")
    }

    private fun frameOf(function: Fn) =
        Frame(function, emptyArray(), LongArray(0)).also { it.cur = it }
}
