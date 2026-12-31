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
 * @param most bytes for the files and for what waits for each device. Whoever comes when nobody
 *   else loads anything gets the file, however large it is. A [SMALL] one is always there.
 */
internal class Downloads(private val most: Long = Runtime.getRuntime().maxMemory() / 3) {
    private class Entry(val content: Deferred<ByteArray>) {
        var users = 0
    }

    private val entries = HashMap<String, Entry>()
    /** Whoever asks first may go away, and the others still want it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Bytes, as [most]. */
    @Volatile
    var used = 0L
        private set

    /** @param send ends when the device has all of it or is gone, not when Ktor has taken it */
    suspend fun use(
        name: String,
        size: Long,
        load: suspend () -> ByteArray,
        send: suspend (ByteArray) -> Unit,
    ) {
        val waiting = minOf(size, CHANNEL) + CONNECTION
        val entry =
            synchronized(entries) {
                val more = if (name in entries) waiting else waiting + size
                val isFull = entries.isNotEmpty() && used + more > most
                if (isFull && size > SMALL)
                    throw Refused("Too many devices load updates. Try it again.", 503)
                used += more
                entries.getOrPut(name) { Entry(scope.async { load() }) }.also { it.users++ }
            }
        try {
            send(entry.content.await())
        } finally {
            synchronized(entries) {
                used -= waiting
                if (--entry.users == 0) {
                    entries.remove(name)
                    used -= size
                }
            }
        }
    }

    internal companion object {
        /** What Ktor has in memory for a device that loads slowly. 1.8 MiB were measured. */
        const val CHANNEL = 2L * 1024 * 1024
        /**
         * Somebody can load large files slowly to keep the others waiting. A withdrawal has less
         * than one KB, and has to arrive all the same.
         */
        const val SMALL = 64L * 1024
        /** What Netty and Linux have, see [listen]. */
        const val CONNECTION = 256L * 1024
    }
}
