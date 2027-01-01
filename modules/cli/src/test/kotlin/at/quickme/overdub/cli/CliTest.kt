package at.quickme.overdub.cli

import at.quickme.overdub.Overdub
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.OverdubLink
import at.quickme.overdub.compiler.format.UpdateWriter
import at.quickme.overdub.op.Op
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.testing.test
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    /** The public key that signs updates, and the one from the safe. */
    private fun keys(file: File) =
        listOf(file, File(file.path.removeSuffix("key") + "backup.key")).map(::keygen)

    private fun keygen(file: File): String {
        val made = run("keygen", "--one", file.path)
        return made.output.trim().lines().last().trim('"')
    }

    /** What `overdubRelease` keeps of an app. */
    private fun release(name: String, build: String, keys: List<String>) {
        val folder = File(dir, "overdub/$name").apply { mkdirs() }
        File(folder, "desktop.manifest").writeText("H\t$build\n")
        File(folder, "keys").writeText(keys.joinToString("\n"))
    }

    private fun publish(key: File, vararg more: String) =
        run(
            *arrayOf("publish", update.path, "--project", dir.path, "--key", key.path),
            *arrayOf("--to", "$dir/site"),
            *more,
        )

    @Test
    fun `a key that the app in the store does not know signs nothing`() {
        val key = File(dir, "overdub.key")
        release("1.4.0", "host", keys(key))
        val other = File(dir, "other.key").also(::keygen)
        val wrong = publish(other)
        assertEquals(1, wrong.statusCode, wrong.output)
        assertContains(wrong.output, "release 1.4.0 does not trust this key")
        assertFalse(File(dir, "site").exists())
        val right = publish(key)
        assertEquals(0, right.statusCode, right.output)
        assertFalse("not known" in right.output, right.output)
        assertContains(right.output, "Its number is 1")
    }

    @Test
    fun `whoever has a key can add one`() {
        val key = File(dir, "overdub.key").also(::keygen)
        val added = File(dir, "next.key")
        assertEquals(88, keygen(added).length)
        assertFalse(File(dir, "next.keys").exists())
        assertEquals(1, run("keygen", "--one", key.path).statusCode)
    }

    @Test
    fun `nobody ends a key by accident`() {
        val key = File(dir, "overdub.key")
        release("1.4.0", "host", keys(key))
        val backup = File(dir, "overdub.backup.key")
        assertEquals(0, publish(key).statusCode)
        val refused = publish(backup)
        assertEquals(1, refused.statusCode, refused.output)
        assertContains(refused.output, "--retire-earlier-keys")
        val taken = publish(backup, "--retire-earlier-keys")
        assertEquals(0, taken.statusCode, taken.output)
        assertEquals(0, publish(backup).statusCode, "the first key has ended already")
        assertContains(publish(key).output, "already have an update of a later key")
        val withdraw = arrayOf("withdraw", "host", "--project", dir.path, "--from", "$dir/site")
        assertEquals(1, run(*withdraw, "--key", key.path).statusCode)
        assertEquals(0, run(*withdraw, "--key", backup.path).statusCode)
    }

    /** The day after the first release, before there was any update or a change in the code. */
    @Test
    fun `a stolen key can end without an update to take back`() {
        val key = File(dir, "overdub.key")
        release("1.4.0", "host", keys(key))
        val backup = File(dir, "overdub.backup.key").path
        val withdraw = arrayOf("withdraw", "host", "--project", dir.path, "--from", "$dir/site")
        File(dir, "site").mkdirs()
        assertEquals(1, run(*withdraw, "--key", backup).statusCode)
        val ended = run(*withdraw, "--key", backup, "--retire-earlier-keys")
        assertEquals(0, ended.statusCode, ended.output)
        assertContains(publish(key).output, "already have an update of a later key")
        val unknown = arrayOf("withdraw", "typo", *withdraw.drop(2).toTypedArray())
        assertEquals(1, run(*unknown, "--key", backup, "--retire-earlier-keys").statusCode)
    }

    /** Its key is another one on purpose, and no app in the store trusts it. */
    @Test
    fun `a preview is taken back with its own key`() {
        release("1.4.0", "host", keys(File(dir, "overdub.key")))
        File(dir, "overdub/1.4.0/desktop.manifest")
            .writeText("H\thost\nuniversal\tu123 inline digest \n")
        val preview = File(dir, "preview.key").also(::keygen)
        val key = SigningKey.read(preview.toPath())
        Site(dir.toPath().resolve("site")).publish("u123", Overdub.nothing("u123"), key)
        val back =
            run(
                *arrayOf("withdraw", "u123", "--project", dir.path),
                *arrayOf("--key", preview.path, "--from", "$dir/site"),
            )
        assertEquals(0, back.statusCode, back.output)
    }

    /** Apps in the store load previews of their family, so this would end their first key. */
    @Test
    fun `nobody ends a key by accident with a preview`() {
        val key = File(dir, "overdub.key")
        release("1.4.0", "host", keys(key))
        val family = "u0123456789abcdef"
        File(dir, "overdub/1.4.0/desktop.manifest")
            .writeText("H\thost\nuniversal\t$family inline digest \n")
        universalUpdate(family, "0011223344556677")
        val backup = File(dir, "overdub.backup.key")
        val refused = publish(backup, "--preview")
        assertEquals(1, refused.statusCode, refused.output)
        assertContains(refused.output, "--retire-earlier-keys")
        assertFalse(File(dir, "site").exists())
        val warned = publish(key, "--preview")
        assertEquals(0, warned.statusCode, warned.output)
        assertContains(warned.output, "Use a key of its own")
        val withdraw = arrayOf("withdraw", family, "--project", dir.path, "--from", "$dir/site")
        val kept = run(*withdraw, "--key", backup.path)
        assertEquals(1, kept.statusCode, kept.output)
        assertContains(kept.output, "--retire-earlier-keys")
        assertEquals(0, publish(backup, "--preview", "--retire-earlier-keys").statusCode)
    }

    private fun universalUpdate(family: String, id: String) {
        val source = Overdub.nothing(family)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(source).toHexString()
        val index = "OVU2 $family $id\n$hash ${source.size}\n\n".encodeToByteArray()
        update.writeBytes(index + source)
    }

    @Test
    fun `the numbers of a thief are not those of the backup key`() {
        val key = File(dir, "overdub.key")
        release("1.4.0", "host", keys(key))
        val site = Site(dir.toPath().resolve("site"))
        val content = Overdub.nothing("host")
        val highest = SignedUpdate.BACK - 1
        val signature =
            SigningKey.read(key.toPath()).sign(SignedUpdate.signedPart(highest, content))
        File(dir, "site/host").mkdirs()
        File(dir, "site/host/stolen.ovd")
            .writeBytes(SignedUpdate(signature, highest, content).toByteArray())
        File(dir, "site/host/latest").writeText("stolen.ovd")
        assertContains(publish(key).output, "the highest number there is")
        val backup = File(dir, "overdub.backup.key")
        val taken = publish(backup, "--retire-earlier-keys")
        assertEquals(0, taken.statusCode, taken.output)
        val number = checkNotNull(site.current("host")).number
        assertTrue(number <= System.currentTimeMillis(), "$number")
    }

    @Test
    fun `an update that no app could load is not published`() {
        val key = File(dir, "overdub.key").also(::keygen)
        val site = Site(File(dir, "site").toPath())
        val failure = runCatching {
            site.publish("host", ByteArray(64 shl 20), SigningKey.read(key.toPath()))
        }
        assertContains(failure.exceptionOrNull()?.message.orEmpty(), "64 MB")
        assertFalse(File(dir, "site").exists())
    }

    @Test
    fun `only local JVM classes prepare a preview`() {
        File(dir, "build/classes/kotlin/iosArm64/main/klib").mkdirs()
        assertFalse(InstalledApp(dir, dir, "iosArm64").localJvm)
        File(dir, "build/classes/kotlin/custom/main/shop")
            .apply { mkdirs() }
            .resolve("AppKt.class")
            .createNewFile()
        assertTrue(InstalledApp(dir, dir, "custom").localJvm)
        assertFalse(InstalledApp(dir, dir, "custom", "1.0").localJvm)
    }

    @Test
    fun `common source compilation respects targets and Gradle properties`() {
        val jvm = InstalledApp(dir, dir, "desktop")
        val android = InstalledApp(dir, dir, "android")
        File(dir, "build/classes/kotlin/desktop/main")
            .apply { mkdirs() }
            .resolve("AppKt.class")
            .createNewFile()
        val key = "kotlin.jvm.enableIncrementalCompilationOfCommonSources"
        assertEquals("-P$key=true", commonSourcesOption(dir, listOf(jvm)))
        assertEquals(null, commonSourcesOption(dir, listOf(android)))
        assertEquals(null, commonSourcesOption(dir, listOf(jvm, android)))
        for (setting in listOf("overdub.incremental=false", "overdub.full=true", "$key = false")) {
            File(dir, "gradle.properties").writeText(setting)
            assertEquals(null, commonSourcesOption(dir, listOf(jvm)), setting)
        }
    }

    @Test
    fun `only signed development APKs can be published`() {
        val key = File(dir, "overdub.key")
        keygen(key)
        val result = run("publish-apk", update.path, "--key", key.path, "--to", dir.path)
        assertEquals(1, result.statusCode, result.output)
        assertContains(result.output, "APK")
        assertFalse(File(dir, "apk").exists())
    }

    @Test
    fun `a published preview can also be linked for the rollout server`() {
        val key = File(dir, "overdub.key")
        keygen(key)
        val family = "u0123456789abcdef"
        val id = "0011223344556677"
        universalUpdate(family, id)
        val other = KeptApp(dir, dir, "2.0", "desktop")
        val digest =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest("$family\n".encodeToByteArray())
                .toHexString()
        other.manifest.parentFile.mkdirs()
        other.manifest.writeText("H\t0123456789abcdef\nuniversal\t$family external $digest \n")
        val archive = checkNotNull(UpdateFile.read(update.toPath()).universal)
        val linked = checkNotNull(other.link(mapOf(family to archive)))
        assertEquals("2.0", linked.module.label)
        val site = File(dir, "site")
        val published =
            run("publish", update.path, "--preview", "--key", key.path, "--to", site.path)
        assertEquals(0, published.statusCode, published.output)
        val preview = File(site, "$family/${File(site, "$family/latest").readText()}")
        val exact = UpdateFile.read(preview.toPath()).delivery()
        assertEquals(id, exact.build)
        assertEquals(null, exact.universal)
    }

    /** No code uses this text. It says what the update can read of the saved state of Android. */
    @Test
    fun `a linked update still says what is in the saved state`() {
        val family = "u0123456789abcdef"
        val source =
            UpdateWriter().apply {
                header(family, "saves")
                v(2)
                text("unused")
                text("name\n0 sample.Mode")
                repeat(11) { v(0) }
                v(Op.SAVES)
                repeat(4) { v(0) }
            }
        val bytes = source.toByteArray()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        val index = "OVU2 $family 0011223344556677\n$hash ${bytes.size}\n\n".encodeToByteArray()
        val linked = UpdateFile.parse(index + bytes).delivery().module
        assertEquals(listOf("name\n0 sample.Mode"), linked.strs.toList())
    }

    @Test
    fun `from the key to an update that the app accepts`() {
        val key = File(dir, "overdub.key")
        val publicKey = keygen(key)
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

        val other = keygen(File(dir, "other.key"))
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
        keygen(key)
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
        keygen(key)
        val site = Site(File(dir, "site").toPath())
        val signing = SigningKey.read(key.toPath())
        // like the update, but from an older version of overdub
        val old = UPDATE.replaceFirst("4f5644310c", "4f56443108").hexToByteArray()
        site.publish("host", old, signing)
        val latest = File(dir, "site/host/latest")
        val before = latest.readText()
        val withdraw = arrayOf("withdraw", "host", "--key", key.path, "--from", "$dir/site")
        val result = run(*withdraw)
        assertEquals(1, result.statusCode)
        assertContains(result.output, "has format 4, but this version of overdub writes format 6")
        assertEquals(before, latest.readText())

        site.publish("host", update.readBytes(), signing)
        assertContains(run(*withdraw).output, "runs as it was shipped")
    }

    @Test
    fun `the way back has to be for a build that gets an update`() {
        val key = File(dir, "overdub.key")
        keygen(key)
        val other = File(dir, "other.ovd").apply { writeBytes(Overdub.nothing("other")) }
        val publish =
            arrayOf("publish", update.path, "--key", key.path, "--server", "http://[::1]:1/x")
        val wrong = run(*publish, "--before", other.path)
        assertContains(wrong.output, "an update for other, but there is no new one")
        val twice = run(*publish, "--before", update.path, "--before", update.path)
        assertContains(twice.output, "two updates are for build host")
    }

    @Test
    fun `a withdrawal goes to one place`() {
        val key = File(dir, "overdub.key")
        release("1.4.0", "host", keys(key))
        val backup = File(dir, "overdub.backup.key").path
        val site = File(dir, "site").apply { mkdirs() }.path
        val server = "http://[::1]:1/x"
        val withdraw = arrayOf("withdraw", "host", "--project", dir.path, "--key", backup)
        val retire = "--retire-earlier-keys"
        assertContains(run(*withdraw, retire).output, "either --from or --server")
        val both = run(*withdraw, retire, "--from", site, "--server", server)
        assertContains(both.output, "either --from or --server")
        assertContains(run(*withdraw, "--server", server).output, retire)
        assertEquals(0, run(*withdraw, retire, "--from", site).statusCode)
    }

    /** Whoever controls it could use up the numbers of the backup key. */
    @Test
    fun `a server with a number far ahead gets nothing signed`() {
        val asked = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            asked += exchange.requestURI.path
            val answer = "${SignedUpdate.BACK - 3}".toByteArray()
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
        try {
            val shop =
                DeploymentServer(
                    "http://127.0.0.1:${server.address.port}/shop",
                    mapOf("OVERDUB_TOKEN" to "token"),
                )
            val key = File(dir, "overdub.key").also(::keygen)
            val problem =
                assertFailsWith<PrintMessage> {
                    shop.withdraw(
                        listOf("host"),
                        SigningKey.read(key.toPath()),
                        leaveOthers = false,
                    )
                }
            assertContains(problem.message.orEmpty(), "Nothing was signed")
            assertEquals(listOf("/shop/rollouts/last"), asked)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a key is never replaced`() {
        val key = File(dir, "overdub.key")
        keygen(key)
        val before = key.readText()
        assertEquals(1, run("keygen", "--one", key.path).statusCode)
        assertEquals(1, run("keygen", key.path).statusCode)
        assertEquals(before, key.readText())
    }

    @Test
    fun `all checkouts of a computer have one identity`() {
        val home = File(dir, "home").toPath()
        val first = Computer.link("a".repeat(64), "main", home)
        val second = Computer.link("b".repeat(64), "camera", home)
        assertTrue(first.isGenuine && second.isGenuine)
        assertEquals(first.computer, second.computer)
        val mode = Files.getPosixFilePermissions(home.resolve("computer.key"))
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), mode)
        val app = "org.test"
        val server = "https://overdub.test/shop"
        assertEquals(first, OverdubLink.parse("$server/dev#$first", app, server))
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
    fun `the commands start without iroh, which needs a newer Java`() {
        val paths = System.getProperty("java.class.path").split(File.pathSeparator)
        val urls = paths.map { File(it).toURI().toURL() }.toTypedArray()
        val withoutIroh =
            object : URLClassLoader(urls, ClassLoader.getPlatformClassLoader()) {
                override fun findClass(name: String): Class<*> {
                    if (name.startsWith("computer.iroh.")) throw ClassNotFoundException(name)
                    return super.findClass(name)
                }
            }
        val main = withoutIroh.loadClass("at.quickme.overdub.cli.MainKt")
        main.getMethod("overdub").invoke(null)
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
        assertEquals(setOf("x"), installedApps(dir).map { it.build }.toSet())
    }

    @Test
    fun `a failed incremental compile gets one clean retry of that task`() {
        val retry = KotlinRetry()
        val task = ":shared:compileKotlinDesktop"
        fun failed(message: String): String? {
            assertEquals(null, retry.line("e: $message"))
            assertEquals(null, retry.line("Execution failed for task '$task'."))
            return retry.line("BUILD FAILED in 1s")
        }
        assertEquals(null, failed("Unresolved reference"))
        for (error in
            listOf(
                "The 'actual' declaration 'Box.<init>' from '<commonMain> for JVM' doesn't match the 'actual' declaration",
                "EXPECT_ACTUAL_IR_MISMATCH",
                "Unhandled intrinsic in ExpressionCodegen",
                "Incremental compilation failed",
            )) {
            assertEquals(task, failed(error))
            assertEquals(null, failed(error))
            assertEquals(null, retry.line("BUILD SUCCESSFUL in 1s"))
        }
        retry.line("Incremental compilation failed")
        retry.line("BUILD SUCCESSFUL in 1s")
        assertEquals(null, failed("Unresolved reference"))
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

    @Test
    fun `hot reload says why Gradle failed, but not twice if the code was wrong`() {
        val shown = ArrayList<String>()
        val log = GradleLog(verbose = false, reasons = true) { shown += it }
        fun build(vararg before: String, reason: String) =
            (before.toList() +
                    listOf("", "FAILURE: Build failed with an exception.", "") +
                    listOf("* What went wrong:", reason, "", "* Try:", "> Run with --info", "") +
                    "BUILD FAILED in 1s")
                .forEach(log::line)
        build("e: App.kt:1:1 wrong", reason = "> Compilation error. See log for more details")
        assertEquals(listOf("e: App.kt:1:1 wrong"), shown)
        build(reason = "> Overdub: libraries changed since the store build:")
        assertEquals("> Overdub: libraries changed since the store build:", shown.last())
        assertEquals(2, shown.size)
    }

    @Test
    fun `a checkout without a build keeps the first key it gets`() {
        val key = DevKey.create(dir)
        assertEquals(key.public, DevKey.of(dir)?.public)
        assertEquals(key.public, DevKey.create(dir).public, "an app may know it already")
        assertEquals(listOf("dev.key"), File(dir, ".gradle/overdub").list()?.toList())
    }

    internal companion object {
        /** The same as in the tests of the runtime, but with files. */
        const val UPDATE =
            "4f5644310c04686f737405312e342e3002077061746368656400000200000002000a0a0000e80100" +
                "0000080002000000020406000000020d000000000000000000000000000000000000000000000000" +
                "00000004" +
                // a.png with the content "one", and b.png, which the update removes
                "05612e706e6703312f6100066f6e65" +
                "05622e706e6700000000"
    }
}
