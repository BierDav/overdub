package at.quickme.overdub.gradle

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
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
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") {
                requests += it.requestURI.path
                val bytes = File(site, it.requestURI.path).takeIf(File::isFile)?.readBytes()
                it.sendResponseHeaders(if (bytes == null) 404 else 200, bytes?.size?.toLong() ?: -1)
                if (bytes != null) it.responseBody.write(bytes)
                it.close()
            }
        }

    @Test
    fun `two installs choose different functions from one signed update`() {
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                id("at.quickme.overdub") version "${app.version}"
            }
            overdub { release = "1" }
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
        app.write("gradle.properties", "overdub.universal=true\n")
        app.write(
            "src/desktopMain/kotlin/Main.kt",
            """
            import at.quickme.overdub.Updates
            import at.quickme.overdub.app.OverdubApp
            fun main(args: Array<String>) {
                Updates.start(args[0], args[1], OverdubApp)
                println(first() + second())
                if (!java.lang.Boolean.getBoolean("hang")) Updates.worked()
                if (args.size == 3) println(Updates.download(args[2]))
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
        source("one", "two")
        app.run("overdubRelease", "classpath")
        val first = install("a")
        source("A", "two")
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        val file = "build/overdub/patch/desktop/update.ovd"
        assertEquals("OVU1", File(app.dir, file).readBytes().decodeToString(0, 4))
        val key = app.output(cli, "keygen", "sign.key").lines().last()
        assertContains(
            app.output(cli, "publish", file, "--key", "sign.key", "--to", "site"),
            "is now",
        )
        val directory = site.listFiles()!!.single()
        val signed = File(directory, File(directory, "latest").readText())
        assertContains(
            app.output(cli, "verify", signed.path, "--public-key", key),
            "signature is good",
        )
        source("A", "B")
        app.run("compileKotlinDesktop")
        assertNotEquals(first, install("b"))
        server.start()
        try {
            assertEquals("onetwo\ntrue", launch("a", key))
            val a = requests.toSet()
            requests.clear()
            assertEquals("AB\ntrue", launch("b", key))
            val b = requests.toSet()
            assertEquals(1, (a - b).size)
            assertEquals(1, (b - a).size)
            assertTrue(a.intersect(b).any { it.endsWith("/latest") })
            assertEquals("Atwo", launch("a", key, offline = true))
            assertEquals("Atwo", launch("b", key, offline = true))
            val part = File(site, (a - b).single())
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
                app.output(cli, "publish", file, "--key", "sign.key", "--to", "site"),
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
            source("one", "two", "fun extra() = 0")
            app.run("compileKotlinDesktop")
            install("c")
            requests.clear()
            assertEquals("onetwo\nfalse", launch("c", key))
            assertEquals(1, requests.size)
        } finally {
            server.stop(0)
        }
        app.delete()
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
