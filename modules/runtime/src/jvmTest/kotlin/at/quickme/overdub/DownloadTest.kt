package at.quickme.overdub

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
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
    private val asked = ArrayList<String>()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") {
                asked += it.requestURI.path
                val file = files[it.requestURI.path]
                it.sendResponseHeaders(if (file == null) 404 else 200, file?.size?.toLong() ?: -1)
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
        return UpdateStore(Folder(directory.path), Signed.KEY, TestHost()).also { it.start(true) }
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
        fun prepare() = Updates.prepare(other, Signed.KEY, TestHost(), address)
        assertFalse(prepare(), "there is none")
        publish(1)
        assertTrue(prepare())
        assertNull(Overdub.active, "nothing changes in this process")
        assertFalse(File(directory, "next").exists(), "nor for Main")
        Overdub.uninstall(force = true)
        UpdateStore(Folder("$other/overdub"), Signed.KEY, TestHost()).start(true)
        assertEquals("1.4.1", Overdub.active?.label)
        assertTrue(prepare(), "it has it already")
    }

    @Test
    fun `an update is fetched once`() {
        assertFalse(start().download(address), "there is none")
        publish(1)
        assertTrue(start().download(address))
        val next = start().also { it.worked() }
        assertEquals("1.4.1", Overdub.active?.label)
        asked.clear()
        assertFalse(next.download(address))
        assertEquals(listOf("/updates/host/latest"), asked)
        publish(2)
        assertTrue(next.download(address))
    }

    @Test
    fun `an update that crashed is not fetched again`() {
        publish(1)
        start().download(address)
        start().crashed(crash)
        asked.clear()
        assertFalse(start().download(address))
        assertNull(Overdub.active)
        assertEquals(listOf("/updates/host/latest"), asked)
    }

    @Test
    fun `an update that is damaged on its way is fetched again`() {
        publish(1, Signed.update(1).copyOf(100))
        val app = start()
        assertFalse(app.download(address))
        assertContains(app.problem.orEmpty(), "refused an update")
        publish(1)
        assertTrue(app.download(address))
    }

    @Test
    fun `a problem with the server is over when it answers again`() {
        publish(1)
        val app = start()
        val latest = files.remove("/updates/host/${"1".padStart(32, '0')}.ovd")
        assertFalse(app.download(address))
        assertContains(app.problem.orEmpty(), "could not be downloaded: 404")
        files["/updates/host/${"1".padStart(32, '0')}.ovd"] = checkNotNull(latest).copyOf(100)
        assertFalse(app.download(address))
        assertContains(app.problem.orEmpty(), "refused an update")
        publish(1)
        assertTrue(app.download(address))
        assertNull(app.problem)
        start().crashed(crash)
        val back = start()
        assertFalse(back.download(address))
        assertContains(back.problem.orEmpty(), "went back", message = "no download changes that")
    }

    @Test
    fun `an update that is damaged after its download is fetched again`() {
        publish(1)
        start().download(address)
        File(directory, "next").writeBytes(ByteArray(0))
        val app = start()
        assertNull(Overdub.active)
        assertTrue(app.download(address))
    }

    @Test
    fun `other answers are no update, and the app says so`() {
        directory.delete()
        val app = start()
        for (answer in listOf("<html>Log in</html>", "../../secret", "no-hash.ovd", "")) {
            files["/updates/host/latest"] = answer.toByteArray()
            asked.clear()
            assertFalse(app.download(address))
            assertEquals(listOf("/updates/host/latest"), asked)
            if (answer == "") assertNull(app.problem, "there is no update, which is no problem")
            else assertContains(app.problem.orEmpty(), "is no update")
        }
        for (wrong in
            listOf(
                "example.com/updates",
                "https://example.com/my updates",
                "file:///",
            )) assertFalse(start().download(wrong), wrong)
        server.stop(0)
        assertFalse(app.download(address), "no server")
        assertContains(app.problem.orEmpty(), "no answer from the server")
        assertFalse(directory.exists(), "an app without updates has no files")
    }

    @Test
    fun `an update does not run if a crash could not be noted`() {
        start().accept(Signed.update(1))
        // a folder in the place of the new file, because root may write everywhere
        assertTrue(File(directory, "memory.new").mkdir())
        val app = start()
        assertNull(Overdub.active)
        assertContains(app.problem.orEmpty(), "cannot write")
        File(directory, "memory.new").delete()
        app.worked()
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
            start().accept(Signed.update(1))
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
