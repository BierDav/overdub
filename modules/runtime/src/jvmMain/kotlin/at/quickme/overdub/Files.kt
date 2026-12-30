package at.quickme.overdub

import java.io.File
import java.io.IOException

internal actual class Folder actual constructor(path: String) {
    private val directory = File(path)
    actual val processes = Processes.of(directory.absolutePath)

    actual fun read(name: String): ByteArray? {
        val file = File(directory, name)
        return try {
            if (file.exists()) file.readBytes() else null
        } catch (_: IOException) {
            throw Unreadable(name)
        }
    }

    actual fun write(name: String, content: ByteArray): Boolean {
        val file = File(directory, name)
        val new = File(directory, "$name.new")
        return try {
            directory.mkdirs()
            new.writeBytes(content)
            // Windows does not replace a file
            new.renameTo(file) || file.delete() && new.renameTo(file)
        } catch (_: IOException) {
            new.delete() // a full disk has better uses for the part that was written
            false
        }
    }

    actual fun delete(name: String) {
        File(directory, name).delete()
    }

    actual fun names(): List<String> = directory.list().orEmpty().toList()

    actual fun placeOf(name: String): String = File(directory, name).path
}

/** On Android. On the desktop the other threads go on. */
internal actual val UNCAUGHT_ENDS_APP: Boolean = System.getProperty("java.vm.name") == "Dalvik"

internal actual fun onCrash(note: (Throwable) -> Unit) {
    val others = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, exception ->
        try {
            note(exception)
        } finally {
            if (others != null) others.uncaughtException(thread, exception)
            else exception.printStackTrace()
        }
    }
}

internal actual val PLATFORM: String = if (UNCAUGHT_ENDS_APP) "android" else "desktop"

internal actual fun placesOf(exception: Throwable): List<String> =
    exception.stackTrace.map { it.toString() }
