package at.quickme.overdub.dev

import java.io.IOException
import java.net.DatagramSocket

/** Android and the desktop run the same classes. */
internal val isAndroid = System.getProperty("java.vm.name") == "Dalvik"

internal actual class Way actual constructor(key: String, onChange: () -> Unit) {
    private val cable = if (isAndroid) Cable(portOf(key), onChange) else null

    actual val address = cable?.address ?: "127.0.0.1:${portOf(key)}"

    actual fun close() {
        cable?.close()
    }
}

/** It is not in `Iroh.kt`, because an older Java already fails to load what is in there. */
internal actual fun whyNoIroh(): String? {
    if (isAndroid) return whyNoSockets()
    val version = System.getProperty("java.specification.version")
    val tooOld = version.substringBefore('.').toInt() < 21
    return if (tooOld) "it needs Java 21, and this app runs on Java $version" else null
}

/** Without the permission Android refuses all of them, also those for the cable. */
private fun whyNoSockets(): String? =
    try {
        DatagramSocket(0).close()
        null
    } catch (e: IOException) {
        "the app needs the permission INTERNET ($e)"
    }
