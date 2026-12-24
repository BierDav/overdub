package at.quickme.overdub

import java.io.File

private val NOT_IN_A_NAME = Regex("[^A-Za-z0-9.]")

/**
 * Android reads fonts only from the assets of the app or from a file, so it gets a file in the
 * cache of the app. The name comes from the content: a file that is there is the right one, unless
 * the device stopped while it was written.
 */
fun ResourceFile.onDisk(): File {
    val folder = File(System.getProperty("java.io.tmpdir"), "overdub")
    val file = File(folder, name.replace(NOT_IN_A_NAME, "_"))
    if (file.length() == size.toLong()) return file
    folder.mkdirs()
    val new = File.createTempFile("new", null, folder)
    new.writeBytes(read())
    // another thread may have been faster, or Windows does not replace a file
    check(new.renameTo(file) || file.length() == size.toLong()) { "cannot write $file" }
    return file
}
