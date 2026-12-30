package at.quickme.overdub

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

internal actual class FileLocks actual constructor(private val folder: String) {
    /** Open until the process ends: closing any stream of a file gives back all of its locks. */
    private var channel: FileChannel? = null
    private val locks = HashMap<Int, FileLock>()

    actual fun take(lock: Int, shared: Boolean, millis: Int): Boolean {
        if (lock in locks) return true
        val end = System.nanoTime() + millis * NANOS
        try {
            val channel = open() ?: return true
            while (true) {
                val taken = channel.tryLock(lock.toLong(), 1, shared)
                if (taken != null) {
                    locks[lock] = taken
                    return true
                }
                if (System.nanoTime() >= end) return false
                Thread.sleep(PAUSE)
            }
        } catch (_: IOException) {
            return true
        } catch (_: OverlappingFileLockException) {
            return true // another class loader of this process
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
    }

    actual fun prepare() {
        File(folder).mkdirs()
    }

    actual fun giveBack(lock: Int) {
        try {
            locks.remove(lock)?.release()
        } catch (_: IOException) {
            // the end of the process does it
        }
    }

    /** Null as long as the app has no updates: then it writes nothing. */
    private fun open(): FileChannel? {
        channel?.let {
            return it
        }
        if (!File(folder).isDirectory) return null
        return RandomAccessFile(File(folder, Processes.FILE), "rw").channel.also { channel = it }
    }

    private companion object {
        const val NANOS = 1_000_000L
        const val PAUSE = 5L
    }
}

internal actual val IS_SIDE_PROCESS: Boolean =
    UNCAUGHT_ENDS_APP &&
        try {
            isSideProcess(File("/proc/self/cmdline").readText())
        } catch (_: IOException) {
            false
        }

/** Android gives a process of its own the name of the app, a colon and the name in the manifest. */
internal fun isSideProcess(commandLine: String) = ':' in commandLine.substringBefore('\u0000')
