package at.quickme.overdub.server

import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.Updates
import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.State
import at.quickme.overdub.console.Step
import at.quickme.overdub.console.Stop
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** One function that returns "patched" and replaces function 0 of the app. Its label is `1.4.0`. */
private val UPDATE =
    ("4f5644310a10" +
        BUILD.toByteArray().toHexString() +
        "05312e342e3002077061746368656400000200000002000a0a0000e80100" +
        "00080002000000020406000000020d00000000000000000000000000000000000000000000000000000000")

/**
 * The app: `<folder> <public key> <server> <what it does>`. Every start is a process of its own.
 */
object App {
    @JvmStatic
    fun main(args: Array<String>) {
        val host =
            object : OverdubHost() {
                override val hostId = BUILD
                override val nFns = 1

                override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) =
                    error("not needed")

                override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int) =
                    error("not needed")
            }
        val (folder, key, server, action) = args
        Updates.start(folder, key, host)
        println("runs ${Overdub.active?.label ?: "as shipped"}")
        check(action != "crash") { "Jane's order is broken" }
        Updates.worked()
        Updates.signal("checkout-done")
        println("waiting ${Updates.download(server, setOf("staff"))}")
        Updates.problem?.let { println("problem $it") }
    }
}

/** The real command line publishes, and a real app asks. */
class WholeWayTest {
    private val folder = createTempDirectory("overdub-whole-way").toFile()

    private fun java(main: String, vararg args: String, token: String = ""): String {
        val process =
            ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").path,
                    "-cp",
                    System.getProperty("java.class.path"),
                    main,
                    *args,
                )
                .redirectErrorStream(true)
                .apply { environment()["OVERDUB_TOKEN"] = token }
                .start()
        return process.inputStream.bufferedReader().readText().also { process.waitFor() }
    }

    @Test
    fun `an update is published, seen, taken back, repaired, and crashes`() = runBlocking {
        val settings =
            Settings(mapOf("OVERDUB_ADMIN_TOKEN" to "admin", "OVERDUB_URL" to "http://localhost"))
        val db = Database("jdbc:sqlite:$folder/server.db")
        val rollouts = Rollouts(db)
        val auth = Auth(settings, db, HttpClient(Java))
        val apps = Apps(db, Git(auth, HttpClient(Java)), rollouts, Messages(settings, db))
        val server =
            embeddedServer(Netty, port = 0, host = "127.0.0.1") {
                    overdub(settings, auth, apps, rollouts, GitHubActions(""))
                }
                .start()
        try {
            val key = File(folder, "overdub.key").path
            val cli = "at.quickme.overdub.cli.MainKt"
            val publicKey = java(cli, "keygen", key).trim().lines().last()
            val admin = User("admin", "Administrator", isAdmin = true)
            val plan = Plan(listOf(Step(groups = listOf("staff")), Step(100)), Stop(devices = 0))
            apps.connect(admin, null, AppSettings("Shop", publicKey, plan))
            val token = apps.token(admin, null, "shop", "test")
            val address =
                "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/shop"
            val update = File(folder, "update.ovd").apply { writeBytes(UPDATE.hexToByteArray()) }
            val data = File(folder, "app").apply { mkdirs() }

            fun start(action: String = "work") =
                java("at.quickme.overdub.server.App", data.path, publicKey, address, action)
            fun publish() =
                java(
                    cli,
                    "publish",
                    update.path,
                    "--key",
                    key,
                    "--server",
                    address,
                    "--title",
                    "Fix it",
                    token = token,
                )

            assertEquals("runs as shipped\nwaiting false\n", start())
            assertContains(
                java(
                    cli,
                    "publish",
                    update.path,
                    "--key",
                    key,
                    "--server",
                    address,
                    token = "overdub_wrong",
                ),
                "not one of shop",
            )
            assertContains(publish(), "goes out: http://localhost/#/rollouts/")
            assertEquals("runs as shipped\nwaiting true\n", start())
            assertEquals("runs 1.4.0\nwaiting false\n", start())
            val first = rollouts.all("shop").single()
            assertEquals(listOf(1, 1, 0), listOf(first.devices, first.worked, first.failed))

            rollouts.act(first.id, "undo", "Jane")
            assertEquals("runs 1.4.0\nwaiting true\n", start())
            repeat(2) { assertEquals("runs as shipped\nwaiting false\n", start()) }

            publish()
            assertEquals("runs as shipped\nwaiting true\n", start())
            assertContains(start("crash"), "runs 1.4.0\n")
            assertContains(start(), "went back from update")
            assertEquals("runs as shipped\nwaiting false\n", start(), "it does not come again")
            val second = checkNotNull(rollouts.rollout(rollouts.all("shop").first().id))
            assertEquals(State.RUNNING, second.state)
            assertEquals(1, second.failed)
            assertContains(
                second.crashes.single().trace,
                "java.lang.IllegalStateException\n    at at.quickme.overdub.server.App.main",
            )
            assertTrue("Jane" !in second.crashes.single().trace)
        } finally {
            server.stop(0, 0)
            db.close()
            folder.deleteRecursively()
        }
    }
}
