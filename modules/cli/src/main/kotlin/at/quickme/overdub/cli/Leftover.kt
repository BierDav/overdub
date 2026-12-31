package at.quickme.overdub.cli

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The continuous build that stays when something kills `overdub dev` without giving it a chance to
 * end Gradle. A file in the [root] of the project remembers it for the next start.
 *
 * Another process can get the same number later. Only together with its start time is it the same.
 */
internal class Leftover(root: File) {
    private val file = File(root, ".gradle/overdub/gradle.pid")

    /** Until [owner] ends by itself, [gradle] is the one to end. Without the file, nobody does. */
    fun record(gradle: ProcessHandle, owner: ProcessHandle = ProcessHandle.current()) {
        val lines = listOf(gradle, owner).map { "${it.pid()} ${it.started() ?: return}" }
        try {
            Files.createDirectories(file.parentFile.toPath())
            val new = Files.createTempFile(file.parentFile.toPath(), "gradle", ".pid")
            try {
                Files.write(new, lines)
                Files.move(new, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(new)
            }
            file.deleteOnExit()
        } catch (_: IOException) {
            // Hot reload works without it.
        }
    }

    /**
     * Ends the Gradle client of an earlier `overdub dev` like [endGradle], and leaves the daemon.
     * Call it only when no other one can run for this project. Any doubt leaves the process alone.
     *
     * @return whether there was one, and it is gone
     */
    fun end(): Boolean {
        val (gradle, owner) = read() ?: return false
        if (owner.process()?.let { owner.isSame(it) ?: true } == true) return false
        val client = gradle.process()?.takeIf { gradle.isSame(it) == true } ?: return false
        if (!client.isGradle()) return false
        client.endGradle()
        try {
            client.onExit().get(PATIENCE, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            return false
        }
        return true
    }

    private fun read(): List<Recorded>? {
        val lines =
            try {
                file.readLines()
            } catch (_: IOException) {
                return null
            }
        return lines
            .map { line ->
                val numbers = line.split(' ').map { it.toLongOrNull() ?: return null }
                if (numbers.size != 2) return null
                Recorded(numbers[0], numbers[1])
            }
            .takeIf { it.size == 2 }
    }

    /** @property started in milliseconds, as the system said at the time */
    private class Recorded(val pid: Long, val started: Long) {
        fun process(): ProcessHandle? = ProcessHandle.of(pid).orElse(null)

        /** Whether [process] has not just got the number of one that ended. Null if unknown. */
        fun isSame(process: ProcessHandle): Boolean? =
            process.started()?.let { it in started - TOLERANCE..started + TOLERANCE }
    }

    private companion object {
        /** Linux counts from the start of the computer, so a corrected clock moves the result. */
        const val TOLERANCE = 2_000L
        const val PATIENCE = 5L
    }
}

private fun ProcessHandle.started(): Long? =
    info().startInstant().map { it.toEpochMilli() }.orElse(null)

/** Windows does not show the arguments of a process. The start time has to be enough there. */
private fun ProcessHandle.isGradle() =
    info().commandLine().map { it.contains("gradle", ignoreCase = true) }.orElse(windows)
