package at.quickme.overdub.dev

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

internal actual fun fetch(url: String): ByteArray? =
    try {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT
        connection.readTimeout = TIMEOUT
        connection.useCaches = false
        connection.inputStream.use { it.readBytes() }
    } catch (_: IOException) {
        null
    }

private const val TIMEOUT = 60_000
