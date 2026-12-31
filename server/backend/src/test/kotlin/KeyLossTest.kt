package at.quickme.overdub.server

import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Step
import at.quickme.overdub.console.Stop
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import java.io.File
import java.sql.DriverManager
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The computer is gone, and so is the server. What is left is a backup of its database and the
 * codes. The installed app has to take the next update all the same, see ADR 0026.
 */
internal class KeyLossTest {
    private val folder = createTempDirectory("overdub-key-loss").toFile()
    private val everybody = Plan(listOf(Step(100, hours = 0)), Stop(devices = 0))
    private val admin = User("admin", "Administrator", isAdmin = true)

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    /** One that really listens, with the [database]. */
    private inner class RunningServer(private val database: File) : AutoCloseable {
        private val settings =
            Settings(mapOf("OVERDUB_ADMIN_TOKEN" to "admin", "OVERDUB_URL" to "http://localhost"))
        private val db = Database("jdbc:sqlite:$database")
        private val rollouts = Rollouts(db)
        private val auth = Auth(settings, db, HttpClient(Java))
        val apps = Apps(db, Git(auth, HttpClient(Java)), rollouts, Messages(settings, db))
        private val server =
            embeddedServer(Netty, port = 0, host = "127.0.0.1") {
                    val signing = Signing(db, settings)
                    val tracks = Tracks(db, rollouts, signing)
                    overdub(settings, auth, apps, rollouts, tracks, signing, GitHubActions(""))
                }
                .start()
        val address = runBlocking {
            "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/shop"
        }

        suspend fun connect(key: String) = apps.connect(admin, null, settingsWith(key))

        suspend fun enter(key: String) = apps.change(admin, null, "shop", settingsWith(key))

        suspend fun token() = apps.token(admin, null, "shop", "computer")

        private fun settingsWith(key: String) = AppSettings("Shop", key, everybody)

        /** As a backup program does it. */
        fun backUp(to: File) =
            DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.createStatement().use { it.execute("VACUUM INTO '$to'") }
            }

        override fun close() {
            server.stop(0, 0)
            db.close()
        }
    }

    private fun computer(name: String) = File(folder, name).apply { mkdirs() }

    /** The code is in a repository, so every computer has the releases. */
    private fun release(vararg keys: String) {
        val release = File(folder, "project/overdub/1.4.0").apply { mkdirs() }
        File(release, "desktop.manifest").writeText("H\t$BUILD\n")
        File(release, "keys").writeText(keys.joinToString("\n"))
    }

    private val project
        get() = arrayOf("--project", File(folder, "project").path)

    private fun publish(
        version: String,
        key: File,
        address: String,
        token: String,
        vararg more: String,
    ) =
        java(
            CLI,
            "publish",
            File(folder, "$version.ovd").apply { writeBytes(update(BUILD, version)) }.path,
            *project,
            *arrayOf("--key", key.path, "--server", address),
            *more,
            token = token,
        )

    private fun app(keys: List<String>, address: String) =
        java(
                "at.quickme.overdub.server.App",
                computer("phone").path,
                keys.joinToString(","),
                address,
                "work",
            )
            .trim()
            .lines()

    @Test
    fun `an app survives the loss of the computer and of the server`() = runBlocking {
        val person = Person()
        val old = computer("old")
        val backup = File(folder, "backup.db")
        val keys: List<String>
        RunningServer(File(folder, "server.db")).use { server ->
            // the server is there before the key
            server.connect("")
            val token = server.token()
            val made = person.run("keygen", "--server", server.address, token = token, folder = old)
            assertContains(made, "publicKeys = listOf(", message = made)
            keys = KEY.findAll(made).map { it.value }.toList()
            assertEquals(2, person.codes.size)
            server.enter(keys[0])
            release(*keys.toTypedArray())
            val again =
                Person()
                    .run("keygen", "x.key", "--server", server.address, token = token, folder = old)
            assertContains(again, "has the key ${keys[0]} on the server already")
            val published = publish("1.4.0", File(old, "overdub.key"), server.address, token)
            assertContains(published, "goes out")
            assertFalse("copy" in published, "nothing to warn about: $published")
            assertEquals(listOf("runs as shipped", "waiting true"), app(keys, server.address))
            assertEquals(listOf("runs 1.4.0", "waiting false"), app(keys, server.address))
            server.backUp(backup)
        }
        // whoever has the backup alone has nothing
        val secret = File(old, "overdub.key").readText().lines()[1]
        val stolen = backup.readBytes().decodeToString()
        for (it in person.codes + secret) assertFalse(it in stolen)

        assertTrue(old.deleteRecursively())
        assertTrue(File(folder, "server.db").delete())
        val new = computer("new")
        RunningServer(backup).use { server ->
            server.apps.revokeAll(admin, null, "shop")
            val token = server.token()
            fun restore(vararg more: String) =
                person.run(
                    *arrayOf("key", "restore", "--server", server.address),
                    *project,
                    *more,
                    token = token,
                    folder = new,
                )
            assertContains(restore(), "A release in overdub/ trusts it.")
            assertContains(
                publish("1.4.1", File(new, "overdub.key"), server.address, token),
                "goes out",
            )
            assertEquals(listOf("runs 1.4.0", "waiting true"), app(keys, server.address))
            assertEquals(listOf("runs 1.4.1", "waiting false"), app(keys, server.address))

            // somebody has found the old computer
            assertContains(restore("--backup-key"), "overdub.backup.key is the backup key")
            server.enter(keys[1])
            val retire = "--retire-earlier-keys"
            val last = File(new, "overdub.backup.key")
            val ended =
                java(
                    CLI,
                    *arrayOf("withdraw", BUILD, retire, "--key", last.path),
                    *project,
                    *arrayOf("--server", server.address),
                    token = token,
                )
            assertContains(ended, "is for everybody")
            assertContains(publish("1.4.2", last, server.address, token, retire), "goes out")
            app(keys, server.address)
            app(keys, server.address)
            assertEquals(listOf("runs 1.4.2", "waiting false"), app(keys, server.address))
            assertFalse(
                "goes out" in publish("6.6.6", File(new, "overdub.key"), server.address, token)
            )

            // and the next backup key, for the next release
            val next = Person()
            val made =
                next.run(
                    *arrayOf("key", "next", last.path, "--server", server.address),
                    token = token,
                    folder = new,
                )
            assertEquals(keys[1], KEY.find(made)?.value, made)
            assertEquals(2, server.apps.keys.all("shop").size)
        }
    }

    /** It is in the store already, and nothing in it may have to change. */
    @Test
    fun `an app that is out with one key survives as well`() = runBlocking {
        val person = Person()
        val old = computer("old")
        val key = File(old, "overdub.key")
        val public = java(CLI, "keygen", "--one", key.path).trim().lines().last().trim('"')
        release(public)
        val backup = File(folder, "backup.db")
        RunningServer(File(folder, "server.db")).use { server ->
            server.connect(public)
            val token = server.token()
            val published = publish("1.4.0", key, server.address, token)
            assertContains(published, "No copy of the signing keys is stored on the server")
            app(listOf(public), server.address)
            assertEquals("runs 1.4.0", app(listOf(public), server.address).first())
            val saved =
                person.run(
                    *arrayOf("key", "save", key.path, "--server", server.address),
                    *project,
                    token = token,
                    folder = old,
                )
            assertContains(saved, "The server has the same file")
            assertEquals(1, person.codes.size)
            server.backUp(backup)
        }
        assertTrue(old.deleteRecursively())
        assertTrue(File(folder, "server.db").delete())
        val new = computer("new")
        RunningServer(backup).use { server ->
            // signed in to the console, and without any token
            File(new, "overdub.keys").writeText(server.apps.keys.file("shop"))
            val back = person.run("key", "restore", *project, folder = new)
            assertContains(back, "overdub.key is the key that signs every update")
            val token = server.token()
            assertContains(
                publish("1.4.1", File(new, "overdub.key"), server.address, token),
                "goes out",
            )
            assertEquals(listOf("runs 1.4.0", "waiting true"), app(listOf(public), server.address))
            assertEquals(listOf("runs 1.4.1", "waiting false"), app(listOf(public), server.address))
        }
    }

    private companion object {
        val KEY = Regex("[A-Za-z0-9+/]{87}=")
    }
}
