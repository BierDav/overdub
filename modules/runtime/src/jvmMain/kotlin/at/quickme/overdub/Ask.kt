package at.quickme.overdub

import java.io.IOException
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
            Answer(status, stream?.use { it.readBytes() } ?: ByteArray(0), getHeaderField("ETag"))
        }
    } catch (_: IOException) {
        null
    } catch (_: URISyntaxException) {
        null
    } catch (_: IllegalArgumentException) {
        null // not a whole address
    } catch (_: SecurityException) {
        null // Android, if the app may not use the network
    }

private const val TIMEOUT = 60_000

internal actual fun inBackground(work: () -> Unit) {
    kotlin.concurrent.thread(isDaemon = true, name = "Overdub", block = work)
}
