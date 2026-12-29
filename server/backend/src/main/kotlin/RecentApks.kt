package at.quickme.overdub.server

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Copies of the last APKs. A computer that sends only a difference needs all of the other APK
 * twice, and a database can take half a minute for 100 MB.
 *
 * @param directory only for this. What is in it from before a crash is deleted.
 * @param limit of all files together. The disk also needs room for uploads.
 */
internal class RecentApks(
    private val directory: File = Files.createTempDirectory("overdub-recent-").toFile(),
    private val limit: Long = 200L * 1024 * 1024,
) {
    private val mutex = Mutex()
    /** The one that was not used for the longest time is the first. */
    private val files = LinkedHashMap<String, File>(16, 0.75f, true)

    init {
        directory.deleteRecursively()
        directory.mkdirs()
    }

    /** @param load writes the APK of [size] bytes to a file, if it is not here */
    suspend fun <T> use(
        id: String,
        size: Long,
        load: suspend (File) -> Unit,
        action: (File) -> T,
    ): T = mutex.withLock {
        try {
            val file =
                files[id]?.takeIf { it.exists() }
                    ?: File(directory, id).also {
                        trim(size)
                        files[id] = it
                        try {
                            load(it)
                        } catch (e: Throwable) {
                            remove(id)
                            throw e
                        }
                    }
            action(file)
        } finally {
            trim()
        }
    }

    /** Moves [file], so that the next upload finds it here. */
    suspend fun add(id: String, file: File) = mutex.withLock {
        val kept = File(directory, id)
        try {
            Files.move(file.toPath(), kept.toPath(), REPLACE_EXISTING)
            files[id] = kept
            trim()
        } catch (_: IOException) {
            // it is in the database, so the next upload only takes longer
        }
    }

    suspend fun forget(ids: List<String>) = mutex.withLock { ids.forEach(::remove) }

    private fun remove(id: String) {
        files.remove(id)?.delete()
    }

    /** @param more that will come */
    private fun trim(more: Long = 0) {
        while (files.isNotEmpty() && files.values.sumOf { it.length() } + more > limit) remove(
            files.keys.first()
        )
    }
}
