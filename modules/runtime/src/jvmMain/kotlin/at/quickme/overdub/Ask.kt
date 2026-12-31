package at.quickme.overdub

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException

internal actual fun ask(url: String, body: ByteArray?, tag: String?): Answer? =
    try {
        (URI(url).toURL().openConnection() as? HttpURLConnection)?.run {
            connectTimeout = TIMEOUT
            readTimeout = TIMEOUT
            useCaches = false
            if (tag != null) setRequestProperty("If-None-Match", tag)
            if (body != null) {
                // only the server that the app names may know what is in it
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                outputStream.use { it.write(body) }
            }
            val status = responseCode
            // an error without a body has no stream at all
            val stream =
                if (status < HttpURLConnection.HTTP_BAD_REQUEST) inputStream else errorStream
            val content = if (stream == null) ByteArray(0) else stream.use(::readLimited)
            if (content == null) Answer(Answer.TOO_LARGE, ByteArray(0))
            else Answer(status, content, getHeaderField("ETag"))
        }
    } catch (_: IOException) {
        null
    } catch (_: URISyntaxException) {
        null
    } catch (_: IllegalArgumentException) {
        null // not a whole address
    } catch (_: SecurityException) {
        // Android. No update can add it, so this has to be seen before the app is in the store.
        throw NoAnswer("the app needs the permission INTERNET in its manifest", kind = WARNING)
    }

/** Null if it is more than [Answer.LIMIT]. */
private fun readLimited(stream: InputStream): ByteArray? {
    val content = ByteArrayOutputStream()
    val part = ByteArray(1 shl 14)
    while (true) {
        val size = stream.read(part)
        if (size < 0) return content.toByteArray()
        if (content.size() + size > Answer.LIMIT) return null
        content.write(part, 0, size)
    }
}

private const val TIMEOUT = 60_000

internal actual fun inBackground(delayMillis: Int, work: () -> Unit) {
    kotlin.concurrent.thread(isDaemon = true, name = "Overdub") {
        if (delayMillis > 0) Thread.sleep(delayMillis.toLong())
        work()
    }
}

/** This is no Android library, so it finds the main thread by name. */
internal actual fun onceStarted(work: () -> Unit) {
    if (!UNCAUGHT_ENDS_APP) return
    try {
        val looper = Class.forName("android.os.Looper")
        val handler = Class.forName("android.os.Handler")
        handler
            .getMethod("post", Runnable::class.java)
            .invoke(
                handler.getConstructor(looper).newInstance(looper.getMethod("getMainLooper")(null)),
                Runnable(work),
            )
    } catch (_: ReflectiveOperationException) {
        // Then a start without a UI counts, as on the desktop.
    }
}
