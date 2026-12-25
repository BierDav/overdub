package at.quickme.overdub.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * The files that devices are loading. After a publish, many load the same one at the same time, so
 * it is in memory once for all of them, and only as long as one of them needs it.
 *
 * @param most what all files together may take. One alone may always be larger.
 */
internal class Downloads(private val most: Long = Runtime.getRuntime().maxMemory() / 3) {
    private class Entry(val size: Long, val content: Deferred<ByteArray>) {
        var users = 0
    }

    private val entries = HashMap<String, Entry>()
    /** Whoever asks first may go away, and the others still want it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun use(
        name: String,
        size: Long,
        load: suspend () -> ByteArray,
        send: suspend (ByteArray) -> Unit,
    ) {
        val entry =
            synchronized(entries) {
                entries
                    .getOrPut(name) {
                        if (entries.isNotEmpty() && entries.values.sumOf { it.size } + size > most)
                            throw Refused("Too many updates are on their way. Try it again.", 503)
                        Entry(size, scope.async { load() })
                    }
                    .also { it.users++ }
            }
        try {
            send(entry.content.await())
        } finally {
            synchronized(entries) { if (--entry.users == 0) entries.remove(name) }
        }
    }
}
