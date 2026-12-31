package at.quickme.overdub.cli

import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import computer.iroh.SecretKey
import computer.iroh.presetMinimal
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Without any other computer: no relays, and nobody who knows addresses. */
class DevServerTest {
    private val key = SecretKey.generate().run { DevKey(toBytes(), public().toString()) }
    /** Its connections end when nobody has it any more. */
    private var endpoint: Endpoint? = null
    private val said = CopyOnWriteArrayList<String>()
    private val root = File("/work/my app")
    private val events = Events()
    private val server =
        DevServer(
            key,
            { it == "host" },
            releaseOf = { build -> "1.3.0".takeIf { build == "kept" } },
            isPublic = false,
            wait = 300,
            known = mapOf("old" to lazy { null }),
            events = events,
            root = root,
        ) {
            said += it
        }

    @AfterTest fun stop() = server.stop()

    /** What `overdub-dev` does in an app. */
    private fun connect(port: Int): Connection = runBlocking {
        val options = EndpointOptions(preset = presetMinimal(), relayMode = RelayMode.disabled())
        val address =
            EndpointAddr(EndpointId.fromString(key.public), null, listOf("127.0.0.1:$port"))
        val name = DevServer.PROTOCOL.encodeToByteArray()
        val iroh = Endpoint.bind(options).also { endpoint = it }
        withTimeout(10_000) { iroh.connect(address, name) }
    }

    private fun Connection.ask(after: Int, build: String = "host", suffix: String = ""): ByteArray =
        runBlocking {
            val stream = openBi()
            stream.send().writeAll("$build\n$after$suffix".encodeToByteArray())
            stream.send().finish()
            withTimeout(10_000) { stream.recv().readToEnd(1_000_000u) }
        }

    @Test
    fun `timed polls follow the Gradle tasks without revealing their paths`() {
        server.start()
        val app = connect(key.port)
        server.beginBuild()
        server.buildLine("> Task :private:overdubModeDesktop")
        val header = app.ask(0, suffix = "\nui/2\n-").decodeToString()
        assertTrue(header.startsWith("ui/2 building:1:compile 0 "), header)
        assertFalse("private" in header)
        server.buildLine("> Task :private:overdubUpdateDesktop")
        val next = app.ask(0, suffix = "\nui/2\nbuilding:1:compile").decodeToString()
        assertTrue(next.startsWith("ui/2 building:1:package 0 "), next)
    }

    @Test
    fun `a failed build reaches the UI, and what is wrong only if it asks`() {
        server.start()
        val app = connect(key.port)
        server.beginBuild()
        assertTrue(
            app.ask(0, suffix = "\nui/2\nidle")
                .decodeToString()
                .startsWith("ui/2 building:1:prepare 0 ")
        )
        // as Kotlin writes it, once for each target
        val error = "e: ${root.toPath().toUri()}/src/App.kt:3:5 Unresolved reference 'x'."
        for (task in listOf("compileKotlinDesktop", "compileAndroidMain")) {
            server.buildLine("> Task :$task FAILED")
            server.buildLine(error)
            server.buildLine("e: file:///home/me/other/Lib.kt:1:1 Expecting an element")
            server.buildLine("another tool: writing /home/me/result.json")
            server.buildLine("")
            server.buildLine("Execution failed for task ':$task'.")
        }
        assertEquals("", app.ask(0, "errors/1").decodeToString(), "the build still runs")
        server.buildLine("BUILD FAILED in 3s")
        assertEquals(
            "ui/2 failed:1 0 0 0\n",
            app.ask(0, suffix = "\nui/2\nbuilding:1:prepare").decodeToString(),
        )
        assertEquals(
            "src/App.kt:3:5 Unresolved reference 'x'.\nLib.kt:1:1 Expecting an element",
            app.ask(0, "errors/1").decodeToString(),
        )
        server.buildLine("BUILD SUCCESSFUL in 1s")
        assertEquals("ui/2 idle 0 0 0\n", app.ask(0, suffix = "\nui/2\nfailed:1").decodeToString())
        assertEquals("", app.ask(0, "errors/1").decodeToString())
    }

    @Test
    fun `ui polls report the payload length while old clients receive the original bytes`() {
        server.start()
        val app = connect(key.port)
        val change = "edit".encodeToByteArray()
        server.offer("host", change)
        assertEquals("ui/2 idle 4 0 0\nedit", app.ask(0, suffix = "\nui/2\n-").decodeToString())
        assertContentEquals(change, app.ask(0))
    }

    @Test
    fun `only the selected APK feed is served over iroh`() {
        val root = kotlin.io.path.createTempDirectory().toFile()
        val feed = root.resolve("org.test.dev/staff").apply { mkdirs() }
        val host = DevServer(key, isPublic = false, apkFeed = feed) {}
        val apk = ByteArray(150_000) { it.toByte() }
        val file = "a".repeat(64) + ".apk"
        val path = "apk/org.test.dev/staff"
        try {
            feed.resolve("latest").writeText("metadata")
            feed.resolve(file).writeBytes(apk)
            feed.resolve("private").writeText("hidden")
            host.start()
            val app = connect(key.port)
            assertEquals("metadata", app.ask(0, "$path/latest").decodeToString())
            assertContentEquals(apk, app.ask(0, "$path/$file"))
            assertTrue(app.ask(0, "$path/private").isEmpty())
            assertTrue(app.ask(0, "$path/../staff/latest").isEmpty())
            assertTrue(app.ask(0, "apk/org.other/staff/latest").isEmpty())
        } finally {
            host.stop()
            root.deleteRecursively()
        }
    }

    @Test
    fun `tagged polls identify the exact offered revision without changing old clients`() {
        server.start()
        val app = connect(key.port)
        val bytes = "update".encodeToByteArray()
        server.offer("host", bytes)
        assertContentEquals(bytes, app.ask(0))
        val response = app.ask(0, suffix = "\ntools/1")
        assertEquals("revision -\nupdate", response.decodeToString())
    }

    @Test
    fun `a tagged app sees each refusal even if the body is unchanged`() {
        server.start()
        val app = connect(key.port)
        val family = "u1234567890abcdef"
        fun publish(name: String) {
            val file = name.encodeToByteArray()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(file).toHexString()
            val index = "OVU2 $family 0123456789abcdef\n$hash ${file.size}\n\n"
            server.offer(family, index.encodeToByteArray() + file, name)
        }
        val refusal = "!requires-new-build"
        val after = refusal.encodeToByteArray().contentHashCode()
        publish("one")
        assertEquals(
            "revision one\n$refusal",
            app.ask(0, "$family:old", "\ntools/1").decodeToString(),
        )
        assertTrue(app.ask(after, "$family:old", "\ntools/1").isEmpty())
        publish("two")
        assertTrue(app.ask(after, "$family:old").isEmpty())
        assertEquals(
            "revision two\n$refusal",
            app.ask(after, "$family:old", "\ntools/1\none").decodeToString(),
        )
        assertTrue(app.ask(after, "$family:old", "\ntools/1\ntwo").isEmpty())
    }

    @Test
    fun `the running app says which build it is before anything is compiled`() {
        server.start()
        val app = connect(key.port)
        app.ask(0, "u1234567890abcdef:unknown")
        app.ask(0, "u1234567890abcdef:0123456789abcdef")
        assertEquals("0123456789abcdef", server.awaitApp(setOf("0123456789abcdef", "other")))
        app.ask(0, "plain")
        assertEquals("plain", server.awaitApp(setOf("plain")), "a build without a family")
    }

    @Test
    fun `an app of another kept release is told how to get changes`() {
        server.start()
        connect(key.port).ask(0, "u1234567890abcdef:kept")
        assertContains(said.single(), "overdub dev --release 1.3.0")
    }

    @Test
    fun `an app asking during the first build waits for a complete comparison`() {
        server.start(preparing = true)
        val app = connect(key.port)
        val first = byteArrayOf(1, 2, 3)
        server.offer("host", first)
        assertTrue(app.ask(0).isEmpty(), "an unfinished build must not reach the app")
        assertFalse(said.any { "an app is connected" in it })
        assertEquals("host", server.awaitApp(setOf("host")))
        server.ready()
        assertContentEquals(first, app.ask(0))
        assertEquals(1, said.count { "an app is connected" in it })
    }

    @Test
    fun `the controls follow the first build without a refusal before it is done`() {
        server.start(preparing = true)
        val app = connect(key.port)
        server.beginBuild()
        fun asks(previous: String) =
            app.ask(0, build = "unknown", suffix = "\nui/2\n$previous").decodeToString()
        assertTrue(asks("-").startsWith("ui/2 building:1:prepare 0 "))
        server.buildLine("BUILD SUCCESSFUL in 1s")
        assertEquals("ui/2 idle 0 0 0\n", asks("building:1:prepare"))
        server.ready()
        val refusal = "!requires-new-build"
        assertEquals("ui/2 idle ${refusal.length} 0 0\n$refusal", asks("-"))
    }

    @Test
    fun `a successful repair can reuse the previous session's unchanged update`() {
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            val installed = InstalledApp(root, root, "desktop")
            val file = root.resolve("build/overdub/dev/desktop/update.ovd")
            file.parentFile.mkdirs()
            val bytes = byteArrayOf(1, 2, 3)
            file.writeBytes(bytes)
            server.start(preparing = true)
            val app = connect(key.port)
            server.firstBuild("BUILD FAILED in 1s") { said += "waiting" }
            assertContains(said, "waiting")
            server.firstBuild("Waiting for changes to input files...") {}
            assertFalse(server.isReady)
            assertTrue(app.ask(0).isEmpty())
            server.firstBuild("BUILD SUCCESSFUL in 1s") {}
            assertTrue(server.isReady)
            installed.poll()?.let { server.offer("host", it) }
            assertContentEquals(bytes, app.ask(0))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `an app waits for the next update`() {
        server.start()
        val app = connect(key.port)
        assertEquals(0, app.ask(0).size, "nothing there yet")
        assertEquals("an app is connected", said.single())
        app.ask(0, "older")
        assertContains(said.last(), "an app of another build")
        val first = byteArrayOf(1, 2, 3)
        thread {
            Thread.sleep(50)
            server.offer("other", byteArrayOf(9))
            server.offer("host", first)
        }
        assertContentEquals(first, app.ask(0))
        assertFalse(said.any { "on the screen" in it }, "it has only fetched it")
        repeat(2) {
            assertEquals(0, app.ask(first.contentHashCode()).size, "it has this one already")
        }
        assertEquals(1, said.count { "on the screen after" in it })

        server.offer("host", first.copyOf())
        app.ask(first.contentHashCode())
        assertEquals(1, said.count { "on the screen after" in it }, "nothing has changed")

        val second = byteArrayOf(4)
        server.offer("host", second)
        assertContentEquals(second, app.ask(0), "the app was started after the change")
        app.ask(second.contentHashCode())
        assertEquals(1, said.count { "on the screen after" in it }, "nobody waited for it")
    }

    /** What `overdub-dev` says before it asks for the next update. */
    private fun Connection.tell(
        update: ByteArray,
        name: String,
        reason: String = "",
        build: String = "host",
    ) = ask(update.contentHashCode(), "result/1\n$build", "\n$name\n$reason")

    private fun Connection.isShownAfter(update: ByteArray): Boolean {
        ask(update.contentHashCode())
        return said.any { "on the screen" in it }
    }

    @Test
    fun `an update that was refused or crashed is never on the screen`() {
        server.start()
        val app = connect(key.port)
        app.ask(0)
        val outcomes =
            mapOf(
                "refused" to "refused, the version before stays: Oops\n    in Screen",
                "needs_build" to "needs a new build, the version before stays: Oops\n    in Screen",
                "restored" to "crashed, an earlier version is back:\nOops\n    in Screen",
                "base_restored" to "crashed, an earlier version is back:\nOops\n    in Screen",
                "crashed" to
                    "crashed, and no earlier version works. Start the app again:\nOops\n    in Screen",
            )
        for ((name, text) in outcomes) {
            val update = name.encodeToByteArray()
            server.offer("host", update, "revision of $name")
            assertContentEquals(update, app.ask(1))
            assertTrue(app.tell(update, name, "Oops\n    in Screen").isEmpty())
            assertFalse(app.isShownAfter(update), name)
            assertEquals(text, said.last())
        }
        val told = events.after(obj())["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("refused", "requires_build", "crashed", "crashed", "crashed"),
            told.map { it.str("type") },
        )
        assertEquals(listOf(null, null, "true", "true", "false"), told.map { it.str("restored") })
        assertEquals("revision of refused", told.first().str("revision"))
        assertEquals("Oops\n    in Screen", told.last().str("reason"))

        // The same update again, after another one that the app has missed.
        val again = "refused".encodeToByteArray()
        server.offer("host", again)
        assertFalse(app.isShownAfter(again), "it still has the refusal")
        // this time it works
        app.ask(1)
        app.tell(again, "restarted")
        assertTrue(app.isShownAfter(again))
        assertEquals(1, said.count { "on the screen after" in it })
        assertEquals(
            "shown",
            events.after(obj())["events"]!!.jsonArray.last().jsonObject.str("type"),
        )
    }

    @Test
    fun `an earlier update that crashes later says nothing about the newest`() {
        server.start()
        val app = connect(key.port)
        app.ask(0)
        val (first, second) = listOf("first", "second").map { it.encodeToByteArray() }
        server.offer("host", first)
        app.ask(1)
        app.tell(first, "shown")
        assertEquals(1, said.count { "on the screen after" in it })
        server.offer("host", second)
        app.ask(first.contentHashCode())
        app.tell(first, "restored")
        assertEquals("crashed, an earlier version is back", said.last())
        app.tell(second, "shown")
        assertContains(said.last(), "on the screen after")
        app.tell(second, "shown")
        assertEquals(2, said.count { "on the screen after" in it }, "once for each save")
    }

    @Test
    fun `it names once what an update could not change`() {
        server.start()
        val app = connect(key.port)
        app.ask(0)
        fun save(name: String, vararg notes: String): String {
            val update = name.encodeToByteArray()
            val report = notes.joinToString("") { "later: start\t$it\t1\n" }
            server.offer("host", update, later = Later.of(report))
            app.ask(1)
            return app.tell(update, "shown").decodeToString()
        }
        // This was so before the command started.
        assertEquals("", save("first", "old"))
        assertEquals(
            "Not shown yet: setup. Build and start the app again.",
            save("second", "old", "setup"),
        )
        assertContains(said.last(), " ms, except setup: build and start the app again")
        assertEquals("", save("third", "old", "setup"))
        assertTrue(said.last().endsWith(" ms"), said.last())

        // Two saves before the app shows the first. Only that one has the news.
        val (one, two) = listOf("one", "two").map { it.encodeToByteArray() }
        val both = Later.of("later: start\tboth\t1\n")
        server.offer("host", one, later = both)
        app.ask(1)
        server.offer("host", two, later = both)
        assertContains(app.tell(one, "shown").decodeToString(), "both")
        assertEquals("on the screen, except both: build and start the app again", said.last())
        app.ask(1)
        assertEquals("", app.tell(two, "shown").decodeToString())

        // The app never shows this one, so the next one says it again.
        val refused = "refused".encodeToByteArray()
        val report = "later: start\tmain\t1\n"
        server.offer("host", refused, later = Later.of(report))
        app.ask(1)
        assertEquals("", app.tell(refused, "refused").decodeToString())
        assertContains(save("fourth", "main"), "main")
        val told = events.after(obj())["events"]!!.jsonArray.map { it.jsonObject.str("notes") }
        assertEquals(
            listOf(null, true, null, true, null, null, true),
            told.map { it?.contains("Not shown") },
        )
    }

    @Test
    fun `only an app that got the update can say something about it`() {
        server.start()
        val app = connect(key.port)
        app.ask(0)
        val update = "update".encodeToByteArray()
        server.offer("host", update)
        app.tell(update, "crashed", "too early")
        app.ask(1)
        app.tell("another".encodeToByteArray(), "crashed", "unknown")
        app.tell(update, "crashed", "unknown", build = "other")
        app.tell(update, "exploded", "a newer app")
        assertEquals(listOf("an app is connected"), said.toList())
        app.tell(update, "refused", "\u001b[2J\u009b1mred\r\u0007\nnext")
        assertEquals("refused, the version before stays: [2J1mred\nnext", said.last())
    }

    @Test
    fun `a dev app asks for the index and only the pieces it needs`() {
        server.start()
        val app = connect(key.port)
        val family = "u1234567890abcdef"
        val file = byteArrayOf(1, 2, 3)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(file).toHexString()
        val index = "OVU2 $family 0123456789abcdef\n$hash 3\n\n".encodeToByteArray()
        server.offer(family, index + file)
        val refused = app.ask(42, "$family:old")
        assertEquals("!requires-new-build", refused.decodeToString())
        assertTrue(app.ask(refused.contentHashCode(), "$family:old").isEmpty())
        assertFalse(said.any { "on the screen" in it })
        assertContentEquals(index, app.ask(0, family))
        assertContentEquals(file, app.ask(0, "$family/$hash"))
        assertTrue(app.ask(0, "another/$hash").isEmpty())
        assertTrue(app.ask(index.contentHashCode(), family).isEmpty())
        assertEquals("!requires-new-build", app.ask(0, "u0000000000000000").decodeToString())
    }

    @Test
    fun `the port only depends on the key`() {
        // The same as in `CableTest` of `overdub-dev`.
        val port = 20_000 + (0xb12b6f2dL % 10_000).toInt()
        assertEquals(port, DevKey(ByteArray(32), "b12b6f2dd0c8751c").port)
    }

    @Test
    fun `only one command at a time can have the key`() {
        server.start()
        assertFailsWith<IOException> { DevServer(key, isPublic = false) {}.start() }
    }

    @Test
    fun `an app comes through the cable`() {
        server.start()
        val cables = Cables(key.port).apply { start() }
        val update = ByteArray(300_000) { it.toByte() }
        server.offer("host", update)
        val local = InetAddress.getByName("127.0.0.1")
        val carried = AtomicInteger()
        DatagramSocket(0, local).use { datagrams ->
            Socket(local, key.port).use { cable ->
                cable.soTimeout = 10_000
                val input = DataInputStream(cable.getInputStream())
                assertEquals(0, input.readUnsignedShort(), "somebody is there")
                val packet = DatagramPacket(ByteArray(65_535), 65_535)
                thread(isDaemon = true) {
                    while (true) {
                        packet.length = 65_535
                        datagrams.receive(packet)
                        val size = packet.length
                        cable.getOutputStream().run {
                            write(byteArrayOf((size shr 8).toByte(), size.toByte()))
                            write(packet.data, 0, size)
                        }
                    }
                }
                thread(isDaemon = true) {
                    while (true) {
                        val data = ByteArray(input.readUnsignedShort()).also(input::readFully)
                        carried.addAndGet(data.size)
                        datagrams.send(DatagramPacket(data, data.size, packet.socketAddress))
                    }
                }
                assertContentEquals(update, connect(datagrams.localPort).ask(0))
            }
        }
        assertTrue(carried.get() > 1000, "at least the start of the connection")
        cables.stop()
    }
}
