package at.quickme.overdub.gradle

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Updates that work, crash and hang, all the way: Gradle builds them, `overdub` publishes them, a
 * web server delivers them, and every start of the app is a process of its own.
 *
 * @param target with a store build that is kept as a release
 * @param command starts the app
 * @param write replaces the body of a function of the app whose result it prints, see [MAIN]
 */
internal class Rollback(
    private val app: TestApp,
    private val target: String,
    private val command: List<String>,
    private val write: (body: String) -> Unit,
) {
    private val cli: String = System.getProperty("overdub.cli")
    private val site = File(app.dir, "site")
    private val key = app.keygen(cli)
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") {
                val file = File(site, it.requestURI.path).takeIf(File::isFile)?.readBytes()
                it.sendResponseHeaders(if (file == null) 404 else 200, file?.size?.toLong() ?: -1)
                if (file != null) it.responseBody.write(file)
                it.close()
            }
            start()
        }

    /** @param shipped what the app prints without an update */
    fun check(shipped: String) =
        try {
            assertEquals(shipped, start())

            publish("return \"first\"")
            assertEquals(shipped, start(), "an update is used from the next start on")
            assertEquals("first", start())

            publish("error(\"a bad update\")")
            assertEquals("first", start())
            val crash = run()
            assertNotEquals(0, crash.waitFor())
            assertContains(crash.inputStream.bufferedReader().readText(), "a bad update")
            repeat(2) { assertEquals("first", start(), "the server still offers the bad update") }

            publish("while (true) {}")
            assertEquals("first", start())
            repeat(2) { startAndKill() }
            assertEquals("first", start())

            publish("return \"repaired\"")
            assertEquals("first", start())
            assertEquals("repaired", start())

            val withdrawn =
                app.output(cli, "withdraw", build(), "--key", "overdub.key", "--from", "site")
            assertContains(withdrawn, "runs as it was shipped")
            assertEquals("repaired", start())
            assertEquals(shipped, start())
        } finally {
            server.stop(0)
        }

    private fun publish(body: String) {
        write(body)
        app.run("overdubUpdate${target.replaceFirstChar(Char::uppercase)}", "-Poverdub.mode=patch")
        val update = "build/overdub/patch/$target/update.ovd"
        val said = app.output(cli, "publish", update, "--key", "overdub.key", "--to", "site")
        assertContains(said, "is now the update for build")
    }

    private fun build() = checkNotNull(site.list()).single()

    private fun run(): Process =
        ProcessBuilder(command + listOf("http://127.0.0.1:${server.address.port}", key))
            .directory(app.dir)
            .redirectErrorStream(true)
            .start()

    /** The last line that the app prints. */
    private fun start(): String =
        run().inputStream.bufferedReader().readText().trim().lines().last()

    /** What users do with an app that shows nothing. */
    private fun startAndKill() {
        val process = run()
        // without this line it was not yet far enough
        process.inputStream.bufferedReader().lineSequence().first { it == STARTED }
        assertEquals(false, process.waitFor(1, TimeUnit.SECONDS), "the update should hang")
        process.destroyForcibly().waitFor()
    }

    companion object {
        private const val STARTED = "started"

        /** The app calls this with the server, the public key and the function that changes. */
        const val MAIN =
            """
            @OptIn(at.quickme.overdub.OverdubInternalApi::class)
            fun withUpdates(server: String, key: String, text: () -> String) {
                at.quickme.overdub.app.OverdubApp.start("files", listOf(key), server, checkNow = false)
                at.quickme.overdub.Updates.checkBlocking()
                println("$STARTED")
                println(text())
                at.quickme.overdub.Updates.confirm()
            }
            """
    }
}
