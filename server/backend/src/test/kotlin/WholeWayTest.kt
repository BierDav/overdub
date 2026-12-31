package at.quickme.overdub.server

import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.UpdateEvent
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
    ("4f5644310c10" +
        BUILD.toByteArray().toHexString() +
        "05312e342e3002077061746368656400000200000002000a0a0000e8010000000800020000000204" +
        "06000000020d0000000000000000000000000000000000000000000000000000000000")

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
        val problems = ArrayList<UpdateEvent>()
        val fine = setOf(UpdateEvent.Kind.READY, UpdateEvent.Kind.UP_TO_DATE)
        Updates.start(host, folder, listOf(key), server, setOf("staff"), checkNow = false) {
            if (it.kind !in fine) problems += it
        }
        println("runs ${Overdub.active?.label ?: "as shipped"}")
        check(action != "crash") { "Jane's order is broken" }
        Updates.confirm()
        Updates.signal("checkout-done")
        println("waiting ${Updates.checkBlocking().kind == UpdateEvent.Kind.READY}")
        problems.forEach { println("problem ${it.message}") }
    }
}

/** The real command line publishes, and a real app asks. */
class WholeWayTest {
    private val folder = createTempDirectory("overdub-whole-way").toFile()

    private fun java(
        main: String,
        vararg args: String,
        token: String = "",
        environment: Map<String, String> = emptyMap(),
    ): String {
        val process =
            ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").path,
                    "-cp",
                    System.getProperty("java.class.path"),
                    main,
                    *args,
                )
                .redirectErrorStream(true)
                .apply {
                    environment()["OVERDUB_TOKEN"] = token
                    environment() += environment
                }
                .start()
        return process.inputStream.bufferedReader().readText().also { process.waitFor() }
    }

    @Test
    fun `a branch gets a track from a checkout, and the app follows it`() = runBlocking {
        val settings =
            Settings(
                mapOf(
                    "OVERDUB_ADMIN_TOKEN" to "admin",
                    "OVERDUB_URL" to "https://overdub.test",
                )
            )
        val db = Database("jdbc:sqlite:$folder/server.db")
        val rollouts = Rollouts(db)
        val auth = Auth(settings, db, HttpClient(Java))
        val apps = Apps(db, Git(auth, HttpClient(Java)), rollouts, Messages(settings, db))
        val signing = Signing(db, settings)
        val tracks = Tracks(db, rollouts, signing)
        val server =
            embeddedServer(Netty, port = 0, host = "127.0.0.1") {
                    overdub(settings, auth, apps, rollouts, tracks, signing, GitHubActions(""))
                }
                .start()
        try {
            val cli = "at.quickme.overdub.cli.MainKt"
            val key = File(folder, "overdub.key").path
            val mainKey = java(cli, "keygen", key).substringAfter("listOf(\"").substringBefore('"')
            val admin = User("admin", "Administrator", isAdmin = true)
            apps.connect(admin, null, AppSettings("Shop", mainKey, Plan.DEFAULT))
            val address =
                "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/shop"
            val home = File(folder, "home")
            fun track(action: String, vararg args: String) =
                java(
                        cli,
                        "track",
                        action,
                        *args,
                        "--server",
                        address,
                        environment = mapOf("HOME" to home.path),
                    )
                    .trim()

            val owner = apps.token(admin, null, "shop", "me")
            val keystore = File(folder, "app.p12").apply { writeBytes(testKeystore) }
            val setup =
                "track setup --application-id at.quickme.shop --version-code 2000000000 --alias app"
            val answer =
                java(
                    cli,
                    *setup.split(' ').toTypedArray(),
                    "--keystore",
                    keystore.path,
                    "--server",
                    address,
                    environment =
                        mapOf(
                            "OVERDUB_TOKEN" to owner,
                            "OVERDUB_KEYSTORE_PASSWORD" to "password",
                        ),
                )
            val trackKey = answer.substringAfter("\"publicKey\":\"").substringBefore('"')
            val laptop = arrayOf("track", "token", "laptop", "--server", address)
            // where the command line looks for it without OVERDUB_TOKEN
            File(home, ".config/overdub/tokens/127.0.0.1/shop").apply {
                parentFile.mkdirs()
                writeText(java(cli, *laptop, environment = mapOf("OVERDUB_TOKEN" to owner)))
            }

            val code = File(folder, "code").apply { mkdirs() }
            fun git(vararg words: String) {
                val command = listOf("git", "-c", "user.name=J", "-c", "user.email=j@test", *words)
                assertEquals(0, ProcessBuilder(command).directory(code).start().waitFor())
            }
            git("init", "--quiet", "--initial-branch", "jane/camera")
            git("commit", "--quiet", "--allow-empty", "--message", "Camera")

            val apk = File(folder, "app.apk")
            apk.writeBytes(testApk("good", mainKey, trackKey))
            val name = at.quickme.overdub.apk.trackOf("jane/camera")
            val link = "https://overdub.test/shop/track/$name"
            val publish = arrayOf("--apk", apk.path, "--project", code.path, "--title", "Camera")
            repeat(2) { // the second time only what is new
                assertEquals(link, track("publish", *publish).lines().last())
            }
            assertEquals(link, track("name", "7", "--branch", "jane/camera"))
            val info = tracks.all("shop", name = name).single()
            assertEquals("PR #7", info.label)
            assertEquals("laptop", info.machine)
            assertEquals(40, info.commit.length)
            assertTrue(info.changes, "nothing of it is pushed")
            assertTrue(info.apk != null)

            val update = File(folder, "update.ovd").apply { writeBytes(UPDATE.hexToByteArray()) }
            assertEquals(link, track("publish", update.path, "--branch", "jane/camera"))
            val data = File(folder, "app").apply { mkdirs() }
            fun start(key: String, address: String) =
                java("at.quickme.overdub.server.App", data.path, key, address, "work")
            assertEquals("runs as shipped\nwaiting false\n", start(mainKey, address))
            assertEquals(
                "runs as shipped\nwaiting true\n",
                start(trackKey, "$address/track/$name"),
            )
            assertEquals(
                "runs 1.4.0\nwaiting false\n",
                start(trackKey, "$address/track/$name"),
            )

            assertEquals("The track has ended.", track("end", "--branch", "jane/camera"))
            assertTrue(tracks.all("shop").none { it.name == name })
        } finally {
            server.stop(0, 0)
            db.close()
            folder.deleteRecursively()
        }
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
                    val signing = Signing(db, settings)
                    val tracks = Tracks(db, rollouts, signing)
                    overdub(settings, auth, apps, rollouts, tracks, signing, GitHubActions(""))
                }
                .start()
        try {
            val key = File(folder, "overdub.key").path
            val cli = "at.quickme.overdub.cli.MainKt"
            val publicKey =
                java(cli, "keygen", key).substringAfter("listOf(\"").substringBefore('"')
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
