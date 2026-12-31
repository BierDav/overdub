package at.quickme.overdub.server

import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.UpdateEvent
import at.quickme.overdub.Updates
import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Seen
import at.quickme.overdub.console.State
import at.quickme.overdub.console.Step
import at.quickme.overdub.console.Stop
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import java.io.File
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.runBlocking

/** One function that returns "patched" and replaces function 0 of the app. Its label is `1.4.0`. */
internal val UPDATE =
    ("4f5644310c10" +
        BUILD.toByteArray().toHexString() +
        "05312e342e3002077061746368656400000200000002000a0a0000e8010000000800020000000204" +
        "06000000020d0000000000000000000000000000000000000000000000000000000000")

/** The same for another build or with another name. */
internal fun update(build: String, name: String = "1.4.0"): ByteArray {
    fun hex(text: String) = (byteArrayOf(text.length.toByte()) + text.toByteArray()).toHexString()
    return UPDATE.replace(hex(BUILD), hex(build)).replace(hex("1.4.0"), hex(name)).hexToByteArray()
}

/**
 * The app: `<folder> <public keys> <server> <what it does>`. Every start is a process of its own.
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
        Updates.start(host, folder, key.split(','), server, setOf("staff"), checkNow = false) {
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

internal const val CLI = "at.quickme.overdub.cli.MainKt"

/** Starts [main] as a process of its own, and waits for its end. */
internal fun java(
    main: String,
    vararg args: String,
    token: String = "",
    environment: Map<String, String> = emptyMap(),
): String {
    val process = javaProcess(main, *args).withEnvironment(token, environment).start()
    return process.inputStream.bufferedReader().readText().also { process.waitFor() }
}

private fun javaProcess(main: String, vararg args: String) =
    ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").path,
        // or Java 24 and later warn about JNA in the middle of what we read
        "--enable-native-access=ALL-UNNAMED",
        "-cp",
        System.getProperty("java.class.path"),
        main,
        *args,
    )

private fun ProcessBuilder.withEnvironment(token: String, more: Map<String, String> = emptyMap()) =
    redirectErrorStream(true).apply {
        environment()["OVERDUB_TOKEN"] = token
        environment() += more
    }

/**
 * The command line in a terminal, with somebody in front of it who keeps the codes that they see.
 *
 * @param codes what they have kept before
 */
internal class Person(val codes: MutableList<String> = mutableListOf()) {
    fun run(vararg args: String, token: String = "", folder: File): String {
        val command = javaProcess(CLI, *args).command()
        // a real terminal, which `script` has on Linux and on a Mac
        val isMac = "Mac" in System.getProperty("os.name")
        val quoted = command.joinToString(" ") { "'$it'" }
        val process =
            ProcessBuilder(
                    if (isMac) listOf("script", "-q", "/dev/null") + command
                    else listOf("script", "-qec", quoted, "/dev/null")
                )
                .directory(folder)
                .withEnvironment(token)
                .start()
        val output = StringBuilder()
        var read = 0
        val input = process.inputStream.reader()
        while (true) {
            val letter = input.read()
            if (letter < 0) break
            output.append(letter.toChar())
            val new = output.substring(read)
            val answer =
                when {
                    new.endsWith("Press Enter to go on.") -> {
                        codes.clear()
                        codes += CODE.findAll(new).map { it.value }
                        ""
                    }
                    new.endsWith("\n> ") ->
                        codes[if ("the backup key" in new) codes.lastIndex else 0]
                    else -> continue
                }
            read = output.length
            process.outputStream.write("$answer\n".toByteArray())
            process.outputStream.flush()
        }
        process.waitFor()
        // what is on the second screen is gone when the command ends
        return output.toString().substringAfterLast("\u001b[?1049l").replace("\r", "")
    }

    private companion object {
        val CODE = Regex("([0-9A-Z]{4}-){6}[0-9A-Z]{4}")
    }
}

/** The real command line publishes, and a real app asks. */
class WholeWayTest {
    private val folder = createTempDirectory("overdub-whole-way").toFile()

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
            val key = File(folder, "overdub.key").path
            val mainKey = java(CLI, "keygen", "--one", key).trim().lines().last().trim('"')
            val admin = User("admin", "Administrator", isAdmin = true)
            apps.connect(admin, null, AppSettings("Shop", mainKey, Plan.DEFAULT))
            val address =
                "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/shop"
            val home = File(folder, "home")
            fun track(action: String, vararg args: String) =
                java(
                        CLI,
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
                    CLI,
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
                writeText(java(CLI, *laptop, environment = mapOf("OVERDUB_TOKEN" to owner)))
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
            val publicKey = java(CLI, "keygen", "--one", key).trim().lines().last().trim('"')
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
                    CLI,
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
                    CLI,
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

    /**
     * Somebody has stolen the first key and a token, for example from CI. Their update cannot be
     * taken back and has the highest number that the server takes. The owner has the backup key and
     * the console.
     */
    @Test
    fun `the backup key ends a stolen one for everybody`() = runBlocking {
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
            val key = File(folder, "overdub.key")
            val backup = File(folder, "overdub.backup.key")
            val keys =
                listOf(key, backup).map {
                    java(CLI, "keygen", "--one", it.path).trim().lines().last().trim('"')
                }
            val release = File(folder, "project/overdub/1.4.0").apply { mkdirs() }
            File(release, "desktop.manifest").writeText("H\t$BUILD\n")
            File(release, "keys").writeText(keys.joinToString("\n"))
            val admin = User("admin", "Administrator", isAdmin = true)
            val plan = Plan(listOf(Step(100)), Stop(devices = 0))
            val careful = Plan(listOf(Step(1, approval = true), Step(100)), Stop(devices = 0))
            apps.connect(admin, null, AppSettings("Shop", keys[0], plan))
            val token = apps.token(admin, null, "shop", "test")
            val address =
                "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/shop"
            fun start(device: String) =
                java(
                        "at.quickme.overdub.server.App",
                        File(folder, device).apply { mkdirs() }.path,
                        keys.joinToString(","),
                        address,
                        "work",
                    )
                    .trim()
                    .lines()
            fun send(command: String, what: String, key: File, vararg more: String) =
                java(
                    CLI,
                    command,
                    what,
                    "--project",
                    File(folder, "project").path,
                    "--key",
                    key.path,
                    "--server",
                    address,
                    *more,
                    token = token,
                )
            fun update(version: String) =
                File(folder, "$version.ovd").apply { writeBytes(update(BUILD, version)) }
            fun stolen(): ByteArray {
                val number = System.currentTimeMillis() + 24.hours.inWholeMilliseconds - 1
                val payload = update("6.6.6").readBytes()
                val pem = key.readText().lines().filter { "KEY" !in it }.joinToString("")
                val signature =
                    Signature.getInstance("SHA256withECDSA").run {
                        val spec = PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem))
                        initSign(KeyFactory.getInstance("EC").generatePrivate(spec))
                        update(SignedUpdate.signedPart(number, payload))
                        sign()
                    }
                return SignedUpdate(signature, number, payload).toByteArray()
            }

            assertContains(send("publish", update("1.4.0").path, key), "goes out")
            assertEquals(listOf("runs as shipped", "waiting true"), start("first"))
            assertEquals(listOf("runs 1.4.0", "waiting false"), start("first"))
            rollouts.publish("shop", "Free money", listOf(stolen()), "somebody")
            assertEquals(listOf("runs 1.4.0", "waiting true"), start("first"))
            assertEquals(listOf("runs 6.6.6", "waiting false"), start("first"))
            assertEquals(listOf("runs as shipped", "waiting true"), start("second"))

            // the emergency
            val retire = "--retire-earlier-keys"
            assertContains(send("withdraw", BUILD, backup, retire), "in the settings of the app")
            apps.change(admin, null, "shop", AppSettings("Shop", keys[1], careful))
            assertContains(send("withdraw", BUILD, backup), retire)
            assertContains(send("withdraw", "f".repeat(16), backup, retire), "typo")
            assertContains(send("withdraw", BUILD, backup, retire), "is for everybody")
            assertTrue(
                runCatching { rollouts.publish("shop", "More", listOf(stolen()), "somebody") }
                    .exceptionOrNull() is Refused
            )
            assertEquals(listOf("runs 6.6.6", "waiting true"), start("first"))
            // this one had it on the disk already, and hears of the end only now
            assertEquals(listOf("runs 6.6.6", "waiting true"), start("second"))
            assertEquals("runs as shipped", start("third").first())
            for (device in listOf("first", "second", "third")) assertEquals(
                listOf("runs as shipped", "waiting false"),
                start(device),
            )

            // the repair, which may go slowly again
            assertContains(send("publish", update("1.4.1").path, backup, retire), "goes out")
            assertEquals(listOf("runs as shipped", "waiting false"), start("first"))
            repeat(2) {
                val rollout = checkNotNull(rollouts.rollout(rollouts.all("shop").first().id))
                val seen = Seen(rollout.step, rollout.plan, rollout.stepSince)
                val action = if (rollout.state == State.PAUSED) "resume" else "continue"
                rollouts.act(rollout.id, action, "Jane", seen)
            }
            for (device in listOf("first", "second", "third", "fourth")) {
                assertEquals(listOf("runs as shipped", "waiting true"), start(device))
                assertEquals(listOf("runs 1.4.1", "waiting false"), start(device))
            }
        } finally {
            server.stop(0, 0)
            db.close()
            folder.deleteRecursively()
        }
    }
}
