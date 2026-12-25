package at.quickme.overdub.cli

import at.quickme.overdub.Overdub
import at.quickme.overdub.SignedUpdate
import com.github.ajalt.clikt.testing.test
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CopyOnWriteArrayList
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

        val withdraw = arrayOf("--key", key.path, "--from", site.path)
        assertEquals(0, run("withdraw", "host", *withdraw).statusCode)
        val nothing = File(site, "host/${File(site, "host/latest").readText()}")
        assertContains(run("inspect", nothing.path).output, "runs as it was shipped")
        assertEquals(0, run("verify", nothing.path, "--public-key", publicKey).statusCode)
        assertEquals(1, run("withdraw", "unknown", *withdraw).statusCode)
    }

    @Test
    fun `every update has a higher number than the last one`() {
        val key = File(dir, "overdub.key")
        run("keygen", key.path)
        val site = Site(File(dir, "site").toPath())
        fun publish() = site.publish("host", byteArrayOf(1), SigningKey.read(key.toPath()))
        fun number() = checkNotNull(site.current("host")).number
        publish()
        assertTrue(number() > 1_700_000_000_000, "the time")

        // published by a computer whose clock is a day ahead
        val ahead = System.currentTimeMillis() + 86_400_000
        val file = File(dir, "site/host/${File(dir, "site/host/latest").readText()}")
        file.writeBytes(SignedUpdate(ByteArray(0), ahead, byteArrayOf(1)).toByteArray())
        publish()
        assertEquals(ahead + 1, number())
    }

    @Test
    fun `an app that reads another format does not get an update that it refuses`() {
        val key = File(dir, "overdub.key")
        run("keygen", key.path)
        val site = Site(File(dir, "site").toPath())
        val signing = SigningKey.read(key.toPath())
        // like the update, but from an older version of overdub
        val old = UPDATE.replaceFirst("4f5644310a", "4f56443108").hexToByteArray()
        site.publish("host", old, signing)
        val latest = File(dir, "site/host/latest")
        val before = latest.readText()
        val withdraw = arrayOf("withdraw", "host", "--key", key.path, "--from", "$dir/site")
        val result = run(*withdraw)
        assertEquals(1, result.statusCode)
        assertContains(result.output, "has format 4, but this version of overdub writes format 5")
        assertEquals(before, latest.readText())

        site.publish("host", update.readBytes(), signing)
        assertContains(run(*withdraw).output, "runs as it was shipped")
    }

    @Test
    fun `the way back has to be for a build that gets an update`() {
        val key = File(dir, "overdub.key")
        run("keygen", key.path)
        val other = File(dir, "other.ovd").apply { writeBytes(Overdub.nothing("other")) }
        val publish =
            arrayOf("publish", update.path, "--key", key.path, "--server", "http://[::1]:1/x")
        val wrong = run(*publish, "--before", other.path)
        assertContains(wrong.output, "an update for other, but there is no new one")
        val twice = run(*publish, "--before", update.path, "--before", update.path)
        assertContains(twice.output, "two updates are for build host")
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
        assertContains(output, "0 texts, 2 files\n  a.png, 3 bytes\n  b.png, removed\n")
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
        val said = CopyOnWriteArrayList<String>()
        val server = DevServer(0, lan = false, wait = 300) { said += it }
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
            assertFalse(said.any { "on the screen" in it }, "it has only fetched it")
            repeat(2) {
                assertEquals(0, ask(first.contentHashCode()).size, "it has this one already")
            }
            assertEquals(1, said.count { "on the screen after" in it })

            server.offer("host", first.copyOf())
            ask(first.contentHashCode())
            assertEquals(1, said.count { "on the screen after" in it }, "nothing has changed")

            val second = byteArrayOf(4)
            server.offer("host", second)
            assertContentEquals(second, ask(0), "the app was started after the change")
            ask(second.contentHashCode())
            assertEquals(1, said.count { "on the screen after" in it }, "nobody waited for it")
        } finally {
            server.stop()
        }
    }

    @Test
    fun `apps are found in the build folders of their modules`() {
        fun built(module: String, manifest: String) =
            File(dir, "$module/build/overdub/installed/desktop.manifest")
                .apply { parentFile.mkdirs() }
                .writeText(manifest)
        built("shared", "H\tx\nV\t2.5.0")
        built(".", "H\tx\nV\t2.5.0")
        built("core", "H\tx\nV\t2.5.0\n@\t:core\tcore.Host") // only a part of the others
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

    internal companion object {
        /** The same as in the tests of the runtime, but with files. */
        const val UPDATE =
            "4f5644310a04686f737405312e342e3002077061746368656400000200000002000a0a0000e80100" +
                "00080002000000020406000000020d00000000000000000000000000000000000000000000000000" +
                "000004" +
                // a.png with the content "one", and b.png, which the update removes
                "05612e706e6703312f6100066f6e65" +
                "05622e706e67000000"
    }
}
