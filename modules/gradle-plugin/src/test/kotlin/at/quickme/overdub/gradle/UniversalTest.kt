package at.quickme.overdub.gradle

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Publish once, before the second app even exists. Each app has its own files and JVM. */
class UniversalTest {
    private val app = TestApp()
    private val cli: String = System.getProperty("overdub.cli")
    private val site = File(app.dir, "site")
    private val requests = CopyOnWriteArrayList<String>()
    private val unchanged = CopyOnWriteArrayList<String>()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") {
                requests += it.requestURI.path
                val bytes = File(site, it.requestURI.path).takeIf(File::isFile)?.readBytes()
                if (bytes != null && it.requestURI.path.endsWith("/current.ovd")) {
                    val tag = bytes.contentHashCode().toString()
                    if (it.requestHeaders.getFirst("If-None-Match") == tag) {
                        unchanged += it.requestURI.path
                        it.sendResponseHeaders(304, -1)
                        it.close()
                        return@createContext
                    }
                    it.responseHeaders.add("ETag", tag)
                }
                it.sendResponseHeaders(if (bytes == null) 404 else 200, bytes?.size?.toLong() ?: -1)
                if (bytes != null) it.responseBody.write(bytes)
                it.close()
            }
        }

    @Test
    fun `two installs choose different functions from one signed update`() {
        project(embed = true)
        source("one", "two")
        app.run("overdubRelease", "classpath")
        val first = install("a")
        source("A", "two")
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        val file = "build/overdub/patch/desktop/update.ovd"
        assertEquals("OVU2", File(app.dir, file).readBytes().decodeToString(0, 4))
        val key = app.keygen(cli, "sign.key")
        assertContains(
            app.output(cli, "publish", file, "--preview", "--key", "sign.key", "--to", "site"),
            "is now",
        )
        val directory = site.listFiles()!!.single()
        val signed = File(directory, File(directory, "latest").readText())
        assertContains(
            app.output(cli, "verify", signed.path, "--public-key", key),
            "signature is good",
        )
        reversed("A", "B")
        app.run("compileKotlinDesktop")
        assertNotEquals(first, install("b"))
        server.start()
        try {
            assertEquals("onetwo\ntrue", launch("a", key))
            val a = requests.toSet()
            requests.clear()
            assertEquals("AB\ntrue", launch("b", key))
            val b = requests.toSet()
            assertEquals(1, (a - b).count { it.endsWith(".part") })
            assertEquals(1, (b - a).count { it.endsWith(".part") })
            assertTrue(a.intersect(b).any { it.endsWith("/latest") })
            assertEquals("Atwo", launch("a", key, offline = true))
            assertEquals("Atwo", launch("b", key, offline = true))
            val part = File(site, (a - b).single { it.endsWith(".part") })
            val correct = part.readBytes()
            part.writeBytes(correct + 1.toByte())
            assertContains(launch("a", key, folder = "tamper"), "false")
            assertTrue(File(app.dir, "data-tamper").walk().none { it.extension == "part" })
            assertEquals("onetwo", launch("a", key, offline = true, folder = "tamper"))
            part.writeBytes(correct)
            requests.clear()
            assertContains(launch("a", key, folder = "tamper"), "true")
            assertEquals("Atwo", launch("a", key, offline = true, folder = "tamper"))
            source("third", "version")
            app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
            assertContains(
                app.output(
                    cli,
                    "publish",
                    file,
                    "--preview",
                    "--key",
                    "sign.key",
                    "--to",
                    "site",
                ),
                "is now",
            )
            assertEquals("Atwo\ntrue", launch("a", key))
            repeat(2) {
                assertEquals("thirdversion", launch("a", key, offline = true, hang = true))
            }
            assertContains(launch("a", key, offline = true), "went back")
            assertEquals("Atwo", launch("a", key, offline = true))
            assertContains(
                app.output(cli, "withdraw", directory.name, "--key", "sign.key", "--from", "site"),
                "runs as it was shipped",
            )
            assertEquals("Atwo\ntrue", launch("a", key))
            assertEquals("onetwo", launch("a", key, offline = true))
            source("one", "two", "class DifferentLayout(val value: Int)")
            app.run("compileKotlinDesktop")
            install("c")
            requests.clear()
            assertEquals("onetwo\nfalse", launch("c", key))
            assertEquals(2, requests.size)
        } finally {
            server.stop(0)
        }
        app.delete()
    }

    @Test
    fun `one compilation gives both inventory modes a signed file each`() {
        project(embed = false)
        val fields = "src/commonMain/kotlin/Fields.kt"
        val plain = "class Fields { val a = 1; val b = 2 }"
        app.write(fields, plain)
        source("first", "a", "fun helper() = \"old\"")
        app.run("overdubRelease", "classpath")
        val first = install("a")
        reversed("other", "b")
        app.write(fields, "class Fields { val b = 2; val a = 1 }")
        app.run("overdubRelease", "-Poverdub.release=2", "-Poverdub.embedInventory=true")
        val second = install("b")
        assertNotEquals(first, second)
        app.write(fields, plain)
        app.write(
            "src/commonMain/kotlin/App.kt",
            """
            fun first() = helper()
            fun second() = "!"
            fun helper() = "live" + Fields().a
        """,
        )
        app.useGradleOfThisBuild()
        val built = app.output(cli, "update")
        assertEquals(1, built.lines().count { it.startsWith("building the updates") }, built)
        val files = File(app.dir, "build/overdub/updates")
        val archive = files.walk().single { it.extension == "ovu" }
        val a = File(files, "1/desktop.ovd")
        val b = File(files, "2/desktop.ovd")
        assertTrue(a.length() < archive.length())
        assertEquals("OVD1", a.readBytes().decodeToString(0, 4))
        assertEquals("OVD1", b.readBytes().decodeToString(0, 4))
        val key = app.keygen(cli, "sign.key")
        assertContains(
            app.output(cli, "publish", a.path, b.path, "--key", "sign.key", "--to", "site"),
            "is now",
        )
        server.start()
        try {
            for ((name, initial) in listOf("a" to "firsta", "b" to "otherb")) {
                requests.clear()
                assertEquals("$initial\ntrue", launch(name, key))
                assertEquals(1, requests.size, requests.toString())
                assertEquals("live1!", launch(name, key, offline = true))
                assertEquals("live1!\nfalse", launch(name, key))
                assertEquals(requests.take(1), unchanged.takeLast(1))
            }
        } finally {
            server.stop(0)
        }
        app.delete()
    }

    @Test
    fun `a slim build can fetch a verified external inventory for a preview published earlier`() {
        project(embed = false)
        source("a", "b")
        app.run("overdubRelease", "classpath")
        // A later build may already call the new helper and still have its old implementation.
        fun withHelper(a: String, b: String) =
            app.write(
                "src/commonMain/kotlin/App.kt",
                """
            fun first() = extra()
            fun extra() = "$a"
            fun second() = "$b"
        """,
            )
        withHelper("A", "b")
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        val key = app.keygen(cli, "sign.key")
        assertContains(
            app.output(
                cli,
                "publish",
                "build/overdub/patch/desktop/update.ovd",
                "--preview",
                "--key",
                "sign.key",
                "--to",
                "site",
            ),
            "is now",
        )
        withHelper("other", "B")
        app.run("compileKotlinDesktop")
        install("new")
        assertContains(
            app.output(
                cli,
                "inventory",
                "build/overdub/installed/desktop.manifest",
                "--to",
                "site",
            ),
            "inventory",
        )
        val inventory = site.walk().single { it.name == "inventory" }
        val bytes = inventory.readBytes()
        server.start()
        try {
            inventory.writeBytes(bytes + 0.toByte())
            assertContains(launch("new", key), "false")
            assertEquals("otherB", launch("new", key, offline = true))
            inventory.writeBytes(bytes)
            assertEquals("otherB\ntrue", launch("new", key))
            assertEquals("Ab", launch("new", key, offline = true))
        } finally {
            server.stop(0)
        }
        app.delete()
    }

    @Test
    fun `a different version of the very same JVM artifact stays compatible`() {
        project(embed = false)
        val jar = File(app.dir, "plain.jar")
        JarOutputStream(jar.outputStream()).use {
            it.putNextEntry(ZipEntry("version.txt"))
            it.write(1)
        }
        for (v in 1..3) {
            val root = "repo/test/plain/$v/plain-$v"
            app.write(
                "$root.pom",
                """
                <project><modelVersion>4.0.0</modelVersion><groupId>test</groupId>
                <artifactId>plain</artifactId><version>$v</version></project>
            """,
            )
            val file = jar.copyTo(File(app.dir, "$root.jar"))
            if (v == 3) file.appendBytes(byteArrayOf(2))
        }
        app.append(
            "settings.gradle.kts",
            """
            val local = dependencyResolutionManagement.repositories.maven { url = uri("repo") }
            dependencyResolutionManagement.repositories.exclusiveContent {
                forRepositories(local)
                filter { includeModule("test", "plain") }
            }
        """,
        )
        app.append(
            "build.gradle.kts",
            """
            val revision = providers.gradleProperty("revision").get()
            kotlin { sourceSets.named("desktopMain") {
                dependencies { implementation("test:plain:" + revision) }
            } }
        """,
        )
        source("a", "b")
        app.run("overdubRelease", "-Prevision=1")
        source("A", "b")
        app.run("overdubUpdateDesktop", "-Prevision=2", "-Poverdub.mode=patch")
        val problem =
            app.runner("overdubUpdateDesktop", "-Prevision=3", "-Poverdub.mode=patch")
                .buildAndFail()
        assertContains(problem.output, "test:plain")
        app.delete()
    }

    /** As it happens with `mavenLocal`. */
    @Test
    fun `an update is refused if a library has other content but the same version`() {
        project(embed = false)
        fun publish(content: Int) {
            app.write(
                "repo/test/plain/1/plain-1.pom",
                """
                <project><modelVersion>4.0.0</modelVersion><groupId>test</groupId>
                <artifactId>plain</artifactId><version>1</version></project>
                """,
            )
            for (name in listOf("plain-1", "plain-1-more")) JarOutputStream(
                    File(app.dir, "repo/test/plain/1/$name.jar").outputStream()
                )
                .use {
                    it.putNextEntry(ZipEntry("$name.txt"))
                    it.write(content)
                }
        }
        publish(1)
        app.append(
            "settings.gradle.kts",
            "dependencyResolutionManagement.repositories.maven { url = uri(\"repo\") }\n",
        )
        app.append(
            "build.gradle.kts",
            """
            kotlin { sourceSets.named("desktopMain") {
                dependencies { implementation("test:plain:1"); implementation("test:plain:1:more") }
            } }
            """,
        )
        source("a", "b")
        app.run("overdubRelease")
        source("A", "b")
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        publish(2)
        val problem = app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail()
        assertContains(problem.output, "test:plain has other content")
        app.delete()
    }

    @Test
    fun `custom and default accessors cannot be mistaken for one another`() {
        project(embed = false)
        fun family(getter: String): String {
            source("a", "b", "class Value { val x: Int = 1\n $getter }")
            app.run("compileKotlinDesktop")
            return File(app.dir, "build/overdub/installed/desktop.manifest")
                .readLines()[1]
                .substringBefore(' ')
        }
        assertNotEquals(family(""), family("get() = field + 1"))
        app.delete()
    }

    @Test
    fun `native wrappers see new functions and matching helpers stay native`() {
        project(embed = false)
        source("one", "two")
        app.run("overdubRelease")
        // The native wrapper calls widgetLabel directly. There is no call in the patched module.
        fun helper(label: String) =
            app.write(
                "src/commonMain/kotlin/App.kt",
                """
            fun first() = extra()
            fun extra() = "current"
            fun second() = "two"
            fun widgetLabel() = "$label"
        """,
            )
        helper("new")
        app.run("overdubRelease", "-Poverdub.release=2")
        helper("old")
        app.run("overdubRelease", "-Poverdub.release=3")
        helper("new")
        app.useGradleOfThisBuild()
        val built = app.output(cli, "update")
        val dir = File(app.dir, "build/overdub/updates")
        val functions = app.output(cli, "inspect", File(dir, "3/desktop.ovd").path, "--functions")
        assertEquals(
            listOf(false, true),
            listOf(File(dir, "2/desktop.ovd").exists(), "widgetLabel" in functions),
            "$built\n$functions",
        )
        app.delete()
    }

    private fun project(embed: Boolean) {
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                id("at.quickme.overdub") version "${app.version}"
            }
            overdub { release = "1"; ${if (embed) "embedInventory = true" else ""} }
            kotlin {
                jvm("desktop")
                sourceSets.named("desktopMain") {
                    dependencies { compileOnly("org.slf4j:slf4j-api:2.0.17") }
                }
            }
            tasks.register("classpath") {
                val files = files(configurations.named("desktopRuntimeClasspath"))
                doLast { file("build/classpath").writeText(files.asPath) }
            }
        """,
        )
        app.write(
            "src/desktopMain/kotlin/Main.kt",
            """
            import at.quickme.overdub.UpdateEvent
            import at.quickme.overdub.Updates
            import at.quickme.overdub.app.OverdubApp
            @OptIn(at.quickme.overdub.OverdubInternalApi::class)
            fun main(args: Array<String>) {
                OverdubApp.start(args[0], listOf(args[1]), args.getOrNull(2), checkNow = false) {
                    if (it.kind == UpdateEvent.Kind.WENT_BACK) println(it.message)
                }
                println(first() + second())
                if (!java.lang.Boolean.getBoolean("hang")) Updates.confirm()
                if (args.size == 3) println(Updates.checkBlocking().kind == UpdateEvent.Kind.READY)
            }
        """,
        )
        app.write(
            "src/desktopMain/kotlin/Optional.kt",
            """
            fun optionalLog() = org.slf4j.LoggerFactory.getILoggerFactory()
            private fun local() = object { val x = 1 }
            """,
        )
    }

    private fun reversed(a: String, b: String) {
        app.write(
            "src/commonMain/kotlin/App.kt",
            """
            fun second() = "$b"
            fun extra() = "extra"
            fun first() = "$a"
        """,
        )
    }

    private fun source(a: String, b: String, extra: String = "") {
        app.write(
            "src/commonMain/kotlin/App.kt",
            """
            fun first() = "$a"
            fun second() = "$b"
            $extra
        """,
        )
    }

    private fun install(name: String): String {
        File(app.dir, "build/classes/kotlin/desktop/main").copyRecursively(File(app.dir, name))
        return File(app.dir, "build/overdub/installed/desktop.manifest").useLines { it.first() }
    }

    private fun launch(
        name: String,
        key: String,
        offline: Boolean = false,
        folder: String = name,
        hang: Boolean = false,
    ): String {
        val path = File(app.dir, "build/classpath").readText()
        val address = "http://127.0.0.1:${server.address.port}"
        return app.output(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Dhang=$hang",
            "-cp",
            name + File.pathSeparator + path,
            "MainKt",
            "data-$folder",
            key,
            *if (offline) emptyArray() else arrayOf(address),
        )
    }
}
