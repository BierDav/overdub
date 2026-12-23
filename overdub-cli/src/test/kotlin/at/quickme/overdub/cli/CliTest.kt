package at.quickme.overdub.cli

import at.quickme.overdub.Overdub
import com.github.ajalt.clikt.testing.test
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CliTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-cli").toFile()
    private val update = File(dir, "update.ovd").apply { writeBytes(UPDATE.hexToByteArray()) }

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun run(vararg arguments: String) = overdub().test(arguments.toList())

    @Test
    fun `from the key to an update that the app accepts`() {
        val key = File(dir, "overdub.key")
        val publicKey = run("keygen", key.path).output.trim().lines().last()
        val mode = Files.getPosixFilePermissions(key.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), mode)

        val site = File(dir, "site")
        val published = run("publish", update.path, "--key", key.path, "--to", site.path)
        assertEquals(0, published.statusCode, published.output)
        // what an app does
        val name = File(site, "host/latest").readText()
        val signed = File(site, "host/$name")
        assertTrue(Overdub.describe(signed.readBytes()) == "host" to "1.4.0")
        assertEquals(0, run("verify", signed.path, "--public-key", publicKey).statusCode)

        val other = run("keygen", File(dir, "other.key").path).output.trim().lines().last()
        assertEquals(1, run("verify", signed.path, "--public-key", other).statusCode)
        assertEquals(1, run("verify", update.path, "--public-key", publicKey).statusCode)

        assertEquals(0, run("withdraw", "host", "--from", site.path).statusCode)
        assertEquals("", File(site, "host/latest").readText())
        assertEquals(1, run("withdraw", "unknown", "--from", site.path).statusCode)
    }

    @Test
    fun `a key is never replaced`() {
        val key = File(dir, "overdub.key")
        run("keygen", key.path)
        val before = key.readText()
        assertEquals(1, run("keygen", key.path).statusCode)
        assertEquals(before, key.readText())
    }

    @Test
    fun `a damaged key gives a message`() {
        val key = File(dir, "overdub.key")
        key.writeText("-----BEGIN PRIVATE KEY-----\nabc=d\n-----END PRIVATE KEY-----\n")
        val result = run("publish", update.path, "--key", key.path, "--to", dir.path)
        assertContains(result.output, "is not a P-256 key")
    }

    @Test
    fun `inspect shows what is in an update`() {
        val output = run("inspect", update.path, "--functions").output
        assertContains(output, "for build   host (1.4.0)")
        assertContains(output, "signed      no")
        assertContains(output, "replaces    1 functions of the app")
        assertContains(output, "at once or at the next start")
    }

    @Test
    fun `a damaged file is a message and no stack trace`() {
        update.writeBytes(update.readBytes().copyOf(40))
        val result = run("inspect", update.path)
        assertEquals(1, result.statusCode)
        assertContains(result.output, "damaged")
    }

    @Test
    fun `an app waits for the next update`() {
        val server = DevServer(0, lan = false, wait = 300) {}
        server.start()
        try {
            fun ask(after: Int) =
                URI("http://127.0.0.1:${server.port}/host?after=$after").toURL().readBytes()
            assertEquals(0, ask(0).size, "nothing there yet")
            val first = byteArrayOf(1, 2, 3)
            thread {
                Thread.sleep(50)
                server.offer("other", byteArrayOf(9))
                server.offer("host", first)
            }
            assertContentEquals(first, ask(0))
            assertEquals(0, ask(first.contentHashCode()).size, "it has this one already")
        } finally {
            server.stop()
        }
    }

    @Test
    fun `apps are found in the build folders of their modules`() {
        for (path in listOf("shared/build/overdub/installed", "build/overdub/installed")) File(
                dir,
                path,
            )
            .apply { mkdirs() }
            .resolve("desktop.manifest")
            .writeText("H\tx")
        val apps = installedApps(dir).associate { it.name to it.task }
        assertEquals(
            mapOf(
                "desktop" to ":overdubUpdateDesktop",
                "shared desktop" to ":shared:overdubUpdateDesktop",
            ),
            apps,
        )
    }

    @Test
    fun `the log shows errors with their reasons and nothing else`() {
        val shown = ArrayList<String>()
        val log = GradleLog(verbose = false) { shown += it }
        """
        > Task :compileKotlinDesktop FAILED
        e: [overdub] patch refused:
        App.kt:3: the reason

        FAILURE: Build failed with an exception.
        """
            .trimIndent()
            .lines()
            .forEach(log::line)
        assertEquals(listOf("e: [overdub] patch refused:", "App.kt:3: the reason"), shown)
        assertFalse(shown.any { "FAILURE" in it })
    }

    private companion object {
        /** The same as in the tests of the runtime. */
        const val UPDATE =
            "4f5644310804686f737405312e342e3002077061746368656400000200000002000a0a0000e80100" +
                "00080002000000020406000000020d00000000000000000000000000000000000000000000000000" +
                "0000"
    }
}
