package at.quickme.overdub

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val crash = IllegalStateException("a secret")

class DownloadTest {
    private val directory = kotlin.io.path.createTempDirectory("overdub-updates").toFile()
    private val files = HashMap<String, ByteArray>()
    private val events = Events()
    private var keys = TrustedKeys(listOf(Signed.KEY))

    /** What the server says about a file that it does not have. */
    private var missing = 404
    private val asked = ArrayList<String>()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") {
                asked += it.requestURI.path
                val file = files[it.requestURI.path]
                it.sendResponseHeaders(
                    if (file == null) missing else 200,
                    file?.size?.toLong() ?: -1,
                )
                if (file != null) it.responseBody.write(file)
                it.close()
            }
            start()
        }
    private val address = "http://127.0.0.1:${server.address.port}/updates/"

    @AfterTest
    fun clean() {
        server.stop(0)
        directory.setWritable(true)
        directory.deleteRecursively()
        Overdub.uninstall(force = true)
    }

    private fun start(): UpdateStore {
        Overdub.uninstall(force = true)
        events.all.clear()
        return UpdateStore(Folder(directory.path), keys, TestHost(), events).also { it.start() }
    }

    private fun publish(update: Int, content: ByteArray = Signed.update(update)) {
        val name = "$update".padStart(32, '0') + ".ovd"
        files["/updates/host/$name"] = content
        files["/updates/host/latest"] = "$name\n".toByteArray()
    }

    @Test
    fun `the update of another track waits in its own folder`() {
        start()
        val other = File(directory, "track").path
        fun prepare() = Updates.prepare(other, listOf(Signed.KEY), TestHost(), address)
        assertFalse(prepare(), "there is none")
        publish(1)
        assertTrue(prepare())
        assertNull(Overdub.active, "nothing changes in this process")
        assertFalse(File(directory, "next").exists(), "nor for Main")
        Overdub.uninstall(force = true)
        UpdateStore(Folder("$other/overdub"), keys, TestHost(), events).start()
        assertEquals("1.4.1", Overdub.active?.label)
        assertTrue(prepare(), "it has it already")
    }

    @Test
    fun `an update is fetched once`() {
        assertFalse(start().finds(address), "there is none")
        publish(1)
        assertTrue(start().finds(address))
        val next = start().also { it.confirm() }
        assertEquals("1.4.1", Overdub.active?.label)
        asked.clear()
        assertFalse(next.finds(address))
        assertEquals(listOf("/updates/host/latest"), asked)
        publish(2)
        assertTrue(next.finds(address))
    }

    @Test
    fun `an update that crashed is not fetched again`() {
        publish(1)
        start().finds(address)
        start().crashed(crash)
        asked.clear()
        assertFalse(start().finds(address))
        assertNull(Overdub.active)
        assertEquals(listOf("/updates/host/latest"), asked)
    }

    @Test
    fun `an update that is damaged on its way is fetched again`() {
        publish(1, Signed.update(1).copyOf(100))
        val app = start()
        assertFalse(app.finds(address))
        assertContains(events.problem.orEmpty(), "refused an update")
        publish(1)
        assertTrue(app.finds(address))
    }

    /** Of up to 64 MB, and it would be reported at every start. */
    @Test
    fun `an update of an ended key is fetched and reported once`() {
        val stolen =
            KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        val point = stolen.public.encoded.takeLast(65).toByteArray()
        keys = TrustedKeys(listOf(Base64.getEncoder().encodeToString(point), Signed.KEY))
        publish(1)
        assertTrue(start().finds(address))
        val content = Signed.payload(2)
        val signature =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(stolen.private)
                update(SignedUpdate.signedPart(2, content))
                sign()
            }
        publish(2, SignedUpdate(signature, 2, content).toByteArray())
        assertEquals(UpdateEvent.Kind.REFUSED, start().check(address, emptySet()).kind)
        asked.clear()
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, start().check(address, emptySet()).kind)
        assertEquals(listOf("/updates/host/latest"), asked)
        assertEquals("1.4.1", Overdub.active?.label)
        publish(3)
        assertTrue(start().finds(address), "the owner has the server again")
    }

    @Test
    fun `a problem with the server is over when it answers again`() {
        publish(1)
        val app = start()
        val latest = files.remove("/updates/host/${"1".padStart(32, '0')}.ovd")
        assertFalse(app.finds(address))
        assertContains(events.problem.orEmpty(), "could not be downloaded: 404")
        files["/updates/host/${"1".padStart(32, '0')}.ovd"] = checkNotNull(latest).copyOf(100)
        assertFalse(app.finds(address))
        assertContains(events.problem.orEmpty(), "refused an update")
        publish(1)
        assertTrue(app.finds(address))
        assertNull(events.problem)
        start().crashed(crash)
        val back = start()
        assertFalse(back.finds(address))
        assertEquals(listOf(UpdateEvent.Kind.WENT_BACK, UpdateEvent.Kind.UP_TO_DATE), events.kinds)
    }

    /** A UI that follows the events must not go from "restart" to "up to date". */
    @Test
    fun `the last event of a check is its result`() {
        publish(1)
        val app = start()
        app.finds(address)
        events.all.clear()
        assertTrue(app.finds(address), "it still waits")
        assertEquals(listOf(READY), events.kinds)
        events.all.clear()
        files.clear()
        missing = 500
        assertTrue(app.finds(address))
        assertEquals(listOf(UpdateEvent.Kind.OFFLINE, READY), events.kinds)
    }

    @Test
    fun `an update that cannot be kept is not hidden by an older one that waits`() {
        publish(1)
        val app = start()
        app.finds(address)
        publish(2)
        // the disk is full
        File(directory, "next.new/file").mkdirs()
        val event = app.check(address, emptySet())
        assertEquals(UpdateEvent.Kind.STORAGE, event.kind)
        assertEquals(event, events.all.last())
        File(directory, "next.new").deleteRecursively()
        assertEquals(2, app.check(address, emptySet()).update)
    }

    @Test
    fun `object storage says 403 for a file that is not there`() {
        missing = 403
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, start().check(address, emptySet()).kind)
        val host =
            object : TestHost() {
                override val inventory = "u1234567890abcdef\n"
            }
        publish(1)
        files["/updates/u1234567890abcdef/latest"] = files.getValue("/updates/host/latest")
        val name = files.getValue("/updates/host/latest").decodeToString().trim()
        files["/updates/u1234567890abcdef/$name"] = Signed.update(1)
        val app = UpdateStore(Folder(directory.path), keys, host, events)
        app.start()
        assertTrue(app.finds(address), "the file for exactly this build is optional")
    }

    @Test
    fun `two checks at the same time share one answer`() {
        publish(1)
        val app = start()
        val open = java.util.concurrent.CountDownLatch(1)
        server.removeContext("/")
        server.createContext("/") {
            asked += it.requestURI.path
            open.await()
            val file = files.getValue(it.requestURI.path)
            it.sendResponseHeaders(200, file.size.toLong())
            it.responseBody.use { out -> out.write(file) }
        }
        val answers = java.util.concurrent.CopyOnWriteArrayList<UpdateEvent.Kind>()
        val threads =
            List(2) {
                kotlin.concurrent.thread { answers += app.check(address, emptySet()).kind }
            }
        while (asked.isEmpty() || threads.none { it.state == Thread.State.WAITING }) Thread.sleep(5)
        open.countDown()
        threads.forEach { it.join() }
        assertEquals(listOf(READY, READY), answers.toList())
        assertEquals(2, asked.size, "the name and the file, once")
    }

    @Test
    fun `an endless answer does not fill the memory`() {
        publish(1, ByteArray(Answer.LIMIT + 1))
        val event = start().check(address, emptySet())
        assertEquals(UpdateEvent.Kind.OFFLINE, event.kind)
        assertContains(event.message, "413")
    }

    @Test
    fun `an app whose files were locked at the start can ask later`() {
        publish(1)
        val app = UpdateStore(Folder(directory.path), keys, TestHost(), events)
        // like an iPhone that nobody has unlocked yet
        val memory = File(directory, "memory").apply { mkdirs() }
        app.start()
        val locked = app.check(address, emptySet())
        assertEquals(UpdateEvent.Kind.STORAGE, locked.kind)
        assertEquals(locked, events.all.last())
        memory.delete()
        assertTrue(app.finds(address))
    }

    @Test
    fun `an update that is damaged after its download is fetched again`() {
        publish(1)
        start().finds(address)
        File(directory, "next").writeBytes(ByteArray(0))
        val app = start()
        assertNull(Overdub.active)
        assertTrue(app.finds(address))
    }

    /** An app may start again when a check says READY. */
    @Test
    fun `an update that does not fit on the disk is no reason to start again`() {
        publish(1)
        start().finds(address)
        start().confirm()
        publish(2)
        assertTrue(start().finds(address))
        val inTheWay = File(directory, "2.ovd/file")
        inTheWay.parentFile.mkdirs()
        inTheWay.writeText("")
        repeat(2) {
            val app = start()
            app.confirm()
            assertEquals(1, app.runningNumber)
            assertEquals(listOf(UpdateEvent.Kind.STORAGE), events.kinds)
            assertEquals(UpdateEvent.Kind.STORAGE, app.check(address, emptySet()).kind)
            assertEquals(UpdateEvent.Kind.STORAGE, app.accept(Signed.update(2)).kind)
        }
        publish(3)
        assertTrue(start().finds(address), "a newer one is worth another try")
        inTheWay.parentFile.deleteRecursively()
        assertEquals(3, start().runningNumber)
    }

    @Test
    fun `a process that stays open hears of an update that another one has taken`() {
        publish(1)
        start().finds(address)
        val old = start().also { it.confirm() }
        fun result() = old.check(address, emptySet()).kind
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, result())
        publish(2)
        start().finds(address)
        val new = start()
        assertEquals(2, new.runningNumber)
        assertEquals(UpdateEvent.Kind.READY, result())
        assertEquals(UpdateEvent.Kind.READY, old.accept(Signed.update(2)).kind)
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, new.check(address, emptySet()).kind)
        new.crashed(crash)
        start()
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, result(), "the app is back at this one")
    }

    @Test
    fun `an old process hears of what the next start runs, not of what has failed`() {
        publish(1)
        start().finds(address)
        val old = start().also { it.confirm() }
        fun result() = old.check(address, emptySet())
        for (number in 2..3) {
            publish(number)
            start().finds(address)
            start().confirm()
        }
        publish(4)
        start().finds(address)
        start().crashed(crash)
        assertEquals(3, start().runningNumber)
        assertEquals(UpdateEvent.Kind.READY, result().kind)
        assertEquals(3, result().update)
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, old.accept(Signed.update(4)).kind)
        assertEquals(UpdateEvent.Kind.READY, old.accept(Signed.update(3)).kind)
        start().takes(Signed.update(Signed.NOTHING))
        assertEquals(null, start().runningNumber)
        assertEquals(UpdateEvent.Kind.READY, result().kind)
        assertEquals(null, result().update)
    }

    @Test
    fun `an old process is not told to start again for an update that has just crashed`() {
        publish(1)
        start().finds(address)
        val old = start().also { it.confirm() }
        publish(2)
        start().finds(address)
        start().crashed(crash)
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, old.check(address, emptySet()).kind)
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, old.accept(Signed.update(2)).kind)
    }

    @Test
    fun `an old version of the app forgets what it has seen when a new one starts`() {
        publish(1)
        start().finds(address)
        val old = start().also { it.confirm() }
        publish(2)
        start().finds(address)
        start().confirm()
        assertEquals(UpdateEvent.Kind.READY, old.check(address, emptySet()).kind)
        UpdateStore(Folder(directory.path), keys, TestHost("newer"), events).start()
        assertEquals(UpdateEvent.Kind.WARNING, old.check(address, emptySet()).kind)
    }

    @Test
    fun `an app says again that it works if the disk was full`() {
        publish(1)
        start().finds(address)
        val app = start()
        val inTheWay = File(directory, "memory.new/file")
        inTheWay.parentFile.mkdirs()
        inTheWay.writeText("")
        app.confirm()
        inTheWay.parentFile.deleteRecursively()
        val memory = File(directory, "memory")
        assertFalse("worked" in memory.readText())
        app.check(address, emptySet())
        assertContains(memory.readText(), "worked")
    }

    @Test
    fun `an app can wait for another check while it hears of the last one`() {
        publish(1)
        val answers = ArrayList<UpdateEvent.Kind>()
        lateinit var app: UpdateStore
        var isFirst = true
        val again = { _: UpdateEvent ->
            if (isFirst) {
                isFirst = false
                kotlin.concurrent
                    .thread { answers += app.check(address, emptySet()).kind }
                    .join(5_000)
            }
        }
        app = UpdateStore(Folder(directory.path), keys, TestHost(), again)
        app.start()
        app.check(address, emptySet())
        assertEquals(listOf(UpdateEvent.Kind.READY), answers.toList())
    }

    @Test
    fun `an update that waits is ready, however often it comes`() {
        val app = start()
        repeat(2) { assertTrue(app.takes(Signed.update(1))) }
        assertFalse(start().takes(Signed.update(1)), "it runs already")
    }

    @Test
    fun `other answers are no update, and the app says so`() {
        directory.delete()
        val app = start()
        for (answer in listOf("<html>Log in</html>", "../../secret", "no-hash.ovd", "")) {
            files["/updates/host/latest"] = answer.toByteArray()
            asked.clear()
            assertFalse(app.finds(address))
            assertEquals(listOf("/updates/host/latest"), asked)
            if (answer == "") assertNull(events.problem, "there is no update, which is no problem")
            else assertContains(events.problem.orEmpty(), "is no update")
        }
        for (wrong in
            listOf(
                "example.com/updates",
                "https://example.com/my updates",
                "file:///",
                "http://example.com/updates",
                "http://localhost:80@example.com/updates",
                "http://127.0.0.1.example.com",
            )) assertFalse(start().finds(wrong), wrong)
        assertEquals(listOf(UpdateEvent.Kind.WARNING), events.kinds, "it needs https")
        server.stop(0)
        assertFalse(app.finds(address), "no server")
        assertContains(events.problem.orEmpty(), "no answer from the server")
        assertFalse(directory.exists(), "an app without updates has no files")
    }

    @Test
    fun `an update does not run if a crash could not be noted`() {
        start().takes(Signed.update(1))
        // a folder in the place of the new file, because root may write everywhere
        assertTrue(File(directory, "memory.new").mkdir())
        val app = start()
        assertNull(Overdub.active)
        assertContains(events.problem.orEmpty(), "cannot write")
        File(directory, "memory.new").delete()
        app.confirm()
        start().crashed(crash)
        assertEquals("1.4.1", Overdub.active?.label)
        start()
        assertNull(Overdub.active, "the update has never worked")
    }

    @Test
    fun `an exception that nobody catches is noted, and the handler of the app still gets it`() {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        try {
            val seen = ArrayList<String?>()
            Thread.setDefaultUncaughtExceptionHandler { _, e -> seen += e.message }
            start().takes(Signed.update(1))
            start()
            Thread { error("crash") }
                .run {
                    start()
                    join()
                }
            assertEquals(listOf<String?>("crash"), seen)
            start()
            assertNull(Overdub.active)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }
}
