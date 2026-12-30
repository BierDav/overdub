package at.quickme.overdub

/** The file is there, but the app cannot read it at the moment. */
internal class Unreadable(file: String) : Exception(file)

/** A folder with small files. Whoever reads one sees the old or the new content, never a part. */
internal expect class Folder(path: String) {
    /** Null if there is no such file. Throws [Unreadable]. */
    fun read(name: String): ByteArray?

    /** Makes the folder if it is not there. False if that was not possible. */
    fun write(name: String, content: ByteArray): Boolean

    fun delete(name: String)

    fun names(): List<String>

    /** Where a file with this name is, for others who read it. */
    fun placeOf(name: String): String

    val processes: Processes
}

/** Whether an exception that nobody catches always ends the app, or only its thread. */
internal expect val UNCAUGHT_ENDS_APP: Boolean

/** Calls [note] for every exception that nobody catches, and then who was there before. */
internal expect fun onCrash(note: (Throwable) -> Unit)
