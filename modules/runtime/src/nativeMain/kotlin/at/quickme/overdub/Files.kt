@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package at.quickme.overdub

import kotlin.experimental.ExperimentalNativeApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSDataWritingAtomic
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.posix.memcpy

internal actual class Folder actual constructor(private val path: String) {
    private val files = NSFileManager.defaultManager
    actual val processes = Processes.of(path)

    actual fun read(name: String): ByteArray? {
        val file = "$path/$name"
        if (!files.fileExistsAtPath(file)) return null
        return (NSData.dataWithContentsOfFile(file) ?: throw Unreadable(name)).toByteArray()
    }

    /**
     * Updates can be downloaded again, and the ID of this installation is not for another phone.
     */
    private val leaveOutOfBackup by lazy {
        NSURL.fileURLWithPath(path).setResourceValue(true, NSURLIsExcludedFromBackupKey, null)
    }

    actual fun write(name: String, content: ByteArray): Boolean {
        files.createDirectoryAtPath(path, withIntermediateDirectories = true, null, null)
        leaveOutOfBackup
        return content.toNSData().writeToFile("$path/$name", NSDataWritingAtomic, null)
    }

    actual fun delete(name: String) {
        files.removeItemAtPath("$path/$name", null)
    }

    actual fun names(): List<String> =
        files.contentsOfDirectoryAtPath(path, null).orEmpty().map { it.toString() }

    actual fun placeOf(name: String): String = "$path/$name"
}

internal actual val UNCAUGHT_ENDS_APP: Boolean = true

internal actual fun onCrash(note: (Throwable) -> Unit) {
    var others: ReportUnhandledExceptionHook? = null
    others = setUnhandledExceptionHook { exception ->
        try {
            note(exception)
        } finally {
            others?.invoke(exception) ?: terminateWithUnhandledException(exception)
        }
    }
}

internal actual val PLATFORM: String = if (Platform.osFamily == OsFamily.IOS) "ios" else "macos"

internal fun NSData.toByteArray(): ByteArray {
    val bytes = ByteArray(length.toInt())
    if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), this.bytes, length) }
    return bytes
}

internal fun ByteArray.toNSData(): NSData =
    if (isEmpty()) NSData()
    else usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }

@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
internal actual fun placesOf(exception: Throwable): List<String> =
    exception.getStackTrace().map { it.trim() }

/** Compose keeps its state only in the process, and takes everything. */
internal actual fun newEntry(c: ICls, m: Module): IO = IOC(c, m)

internal actual fun dropStateOfOtherVersions(version: String) = Unit
