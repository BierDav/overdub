@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package at.quickme.overdub

import kotlin.experimental.ExperimentalNativeApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.Foundation.NSFileManager
import platform.posix.EACCES
import platform.posix.EAGAIN
import platform.posix.F_RDLCK
import platform.posix.F_SETLK
import platform.posix.F_UNLCK
import platform.posix.F_WRLCK
import platform.posix.O_CREAT
import platform.posix.O_RDWR
import platform.posix.SEEK_SET
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.flock
import platform.posix.open
import platform.posix.usleep

/**
 * Only on macOS. An iOS app has one process, and the system ends it if it is suspended with a lock
 * in a folder that it shares with its extensions.
 */
internal actual class FileLocks actual constructor(private val folder: String) {
    /** Open until the process ends: closing a file gives back all locks in it. */
    private var file = -1
    private val locks = HashSet<Int>()

    actual fun take(lock: Int, shared: Boolean, millis: Int): Boolean {
        if (lock in locks || !isOpen()) return true
        var left = millis
        while (!set(lock, if (shared) F_RDLCK else F_WRLCK)) {
            if (errno != EAGAIN && errno != EACCES) return true
            if (left <= 0) return false
            usleep((PAUSE * MICROS).convert())
            left -= PAUSE
        }
        locks += lock
        return true
    }

    actual fun prepare() {
        NSFileManager.defaultManager.createDirectoryAtPath(folder, true, null, null)
    }

    actual fun giveBack(lock: Int) {
        if (locks.remove(lock)) set(lock, F_UNLCK)
    }

    private fun set(lock: Int, type: Int): Boolean = memScoped {
        val range = alloc<flock>()
        range.l_type = type.convert()
        range.l_whence = SEEK_SET.convert()
        range.l_start = lock.convert()
        range.l_len = 1
        fcntl(file, F_SETLK, range.ptr) == 0
    }

    /** Not as long as the app has no updates: then it writes nothing. */
    private fun isOpen(): Boolean {
        if (file < 0 && Platform.osFamily == OsFamily.MACOSX)
            if (NSFileManager.defaultManager.fileExistsAtPath(folder))
                file = open("$folder/${Processes.FILE}", O_RDWR or O_CREAT, MODE)
        return file >= 0
    }

    private companion object {
        const val PAUSE = 5
        const val MICROS = 1_000

        /** Read and write, for the owner. */
        const val MODE = 0x180
    }
}

internal actual val IS_SIDE_PROCESS: Boolean = false
