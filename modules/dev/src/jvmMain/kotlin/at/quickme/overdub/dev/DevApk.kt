package at.quickme.overdub.dev

import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/** Stream one file from the explicitly chosen dev host, with a bound even for a faulty peer. */
suspend fun downloadDevApk(
    server: String,
    path: String,
    limit: Long,
    out: OutputStream,
    progress: (Long) -> Unit = {},
) {
    val key = server.removePrefix("overdub://dev/")
    require(isKey(key) && path.startsWith("apk/") && '\n' !in path)
    whyNoIroh()?.let { error(it) }
    val iroh = Iroh()
    var connection: Connected? = null
    val way = Way(key) { connection?.close() }
    try {
        val computer = withTimeout(15_000) { iroh.connect(key, way.address) }
        connection = computer
        val reply = withTimeout(15_000) { computer.ask("$path\n0".encodeToByteArray()) }
        var total = 0L
        while (true) {
            val part = withTimeout(15_000) { reply.read() }
            if (part.isEmpty()) break
            total += part.size
            require(total <= limit) { "Oversized APK response" }
            out.write(part)
            progress(total)
        }
    } catch (e: Gone) {
        throw IOException("APK host is unavailable", e)
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw IOException("APK host timed out", e)
    } finally {
        way.close()
        connection?.close()
        iroh.close()
    }
}
