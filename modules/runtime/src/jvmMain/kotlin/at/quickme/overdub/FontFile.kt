package at.quickme.overdub

import java.io.File
import java.io.IOException

private val NOT_IN_A_NAME = Regex("[^A-Za-z0-9.]")

/**
 * The font as a file for Android. [Updates] has put it there before the UI started. For hot reload,
 * and for apps that keep updates in their own way, it is written to the cache of the app now. Null
 * if that is not possible.
 */
@OverdubCompilerApi
fun ResourceFile.onDisk(): File? {
    place?.let {
        return File(it)
    }
    val folder = File(System.getProperty("java.io.tmpdir"), "overdub")
    // the name comes from the content, so a file that is there is the right one
    val file = File(folder, name.replace(NOT_IN_A_NAME, "_"))
    if (file.length() == size.toLong()) return file
    return try {
        folder.mkdirs()
        val new = File.createTempFile("new", null, folder)
        new.writeBytes(read())
        // another thread may have been faster, or Windows does not replace a file
        file.takeIf { new.renameTo(it) || it.length() == size.toLong() }
    } catch (_: IOException) {
        null
    }
}
