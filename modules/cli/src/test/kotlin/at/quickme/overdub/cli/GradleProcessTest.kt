package at.quickme.overdub.cli

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GradleProcessTest {
    private val root = Files.createTempDirectory("overdub-wrapper").toFile()
    private val record = File(root, ".gradle/overdub/gradle.pid")
    private val started = ArrayList<Process>()

    @AfterTest
    fun clean() {
        for (process in started) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly().waitFor()
        }
        root.deleteRecursively()
    }

    /** The wrapper for Windows doesn't replace itself with Gradle, so two processes have to end. */
    @Test
    fun `ending the wrapper ends the client that it started`() {
        val gradle = start()
        val clients = gradle.children().toList()
        assertTrue(clients.isNotEmpty() || !windows)
        gradle.endGradle()
        assertTrue(gradle.waitFor(10, TimeUnit.SECONDS))
        for (client in clients) client.onExit().get(10, TimeUnit.SECONDS)
    }

    @Test
    fun `the next start ends a Gradle whose owner was killed`() {
        val gradle = start()
        val clients = gradle.children().toList()
        assertTrue(clients.isNotEmpty() || !windows)
        recordOfDeadOwner(gradle)
        assertTrue(Leftover(root).end())
        assertTrue(gradle.waitFor(10, TimeUnit.SECONDS))
        for (client in clients) client.onExit().get(10, TimeUnit.SECONDS)
        assertFalse(Leftover(root).end(), "nothing is left")
    }

    @Test
    fun `a process that got the number of Gradle later survives`() {
        val gradle = start()
        recordOfDeadOwner(gradle)
        val (client, owner) = record.readLines()
        val (pid, time) = client.split(' ')
        for (other in listOf(time.toLong() - 10_000, time.toLong() + 10_000)) {
            record.writeText("$pid $other\n$owner\n")
            assertFalse(Leftover(root).end())
        }
        assertSurvives(gradle)
    }

    @Test
    fun `Gradle survives as long as its owner is alive`() {
        val gradle = start()
        Leftover(root).record(gradle.toHandle())
        assertFalse(Leftover(root).end())
        assertSurvives(gradle)
    }

    /** Windows does not show the arguments, so there is nothing to compare. */
    @Test
    fun `a process that is not Gradle survives`() {
        if (windows) return
        val other = ProcessBuilder("sleep", "60").start().also(started::add)
        recordOfDeadOwner(other)
        assertFalse(Leftover(root).end())
        assertSurvives(other)
    }

    @Test
    fun `a damaged file is ignored`() {
        val gradle = start()
        recordOfDeadOwner(gradle)
        val good = record.readText()
        val client = good.lines().first()
        for (text in
            listOf(
                "",
                "\n",
                "x",
                client,
                "$client\n",
                "$client\nx y",
                "$good$client",
                "${gradle.pid()}\n1",
            )) {
            record.writeText(text)
            assertFalse(Leftover(root).end(), text)
        }
        record.delete()
        assertFalse(Leftover(root).end(), "no file")
        // Neither reading nor writing works if a folder has its name.
        File(record, "folder").mkdirs()
        assertFalse(Leftover(root).end(), "a folder")
        Leftover(root).record(gradle.toHandle())
        assertEquals(listOf(record.name), record.parentFile.list()?.toList(), "no temporary file")
        assertSurvives(gradle)
    }

    private fun assertSurvives(process: Process) =
        assertFalse(process.waitFor(300, TimeUnit.MILLISECONDS))

    /** As if `overdub dev` had started [gradle] and was killed. */
    private fun recordOfDeadOwner(gradle: Process) {
        val owner = start()
        Leftover(root).record(gradle.toHandle(), owner.toHandle())
        owner.descendants().forEach { it.destroyForcibly() }
        owner.destroyForcibly().waitFor()
        assertEquals(2, record.readLines().size)
    }

    /** Its command has the name of the wrapper, as that of the real client has. */
    private fun start(): Process {
        val wrapper = root.resolve(if (windows) "gradlew.bat" else "gradlew")
        // Windows may still read the one that runs.
        if (!wrapper.exists())
            wrapper.writeText(
                if (windows) "@echo off\r\nping -n 60 127.0.0.1\r\n"
                else "#!/bin/sh\necho\nread line\n"
            )
        wrapper.setExecutable(true)
        val gradle = startGradle(root, emptyList()).also(started::add)
        // Its first line says that the client runs.
        gradle.inputStream.bufferedReader().readLine()
        return gradle
    }
}
