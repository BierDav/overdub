package at.quickme.overdub.cli

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

class GradleProcessTest {
    /** The wrapper for Windows doesn't replace itself with Gradle, so two processes have to end. */
    @Test
    fun `ending the wrapper ends the client that it started`() {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val root = Files.createTempDirectory("overdub-wrapper").toFile()
        val wrapper = root.resolve(if (windows) "gradlew.bat" else "gradlew")
        wrapper.writeText(
            if (windows) "@echo off\r\nping -n 60 127.0.0.1\r\n" else "#!/bin/sh\nexec sleep 60\n"
        )
        wrapper.setExecutable(true)
        val gradle = startGradle(root, emptyList())
        try {
            // Its first line says that the client runs.
            if (windows) gradle.inputStream.bufferedReader().readLine()
            val clients = gradle.children().toList()
            assertTrue(clients.isNotEmpty() || !windows)
            gradle.endGradle()
            assertTrue(gradle.waitFor(10, TimeUnit.SECONDS))
            for (client in clients) client.onExit().get(10, TimeUnit.SECONDS)
        } finally {
            gradle.descendants().forEach { it.destroyForcibly() }
            gradle.destroyForcibly().waitFor()
            root.deleteRecursively()
        }
    }
}
