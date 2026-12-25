package at.quickme.overdub.dev

/** Android and the desktop run the same classes. */
internal val isAndroid = System.getProperty("java.vm.name") == "Dalvik"

internal actual class Way actual constructor(key: String, onChange: () -> Unit) {
    private val cable = if (isAndroid) Cable(portOf(key), onChange) else null

    actual val address = cable?.address ?: "127.0.0.1:${portOf(key)}"

    actual fun close() {
        cable?.close()
    }
}

/**
 * It is not in `Iroh.kt`, because an older Java already fails to load what is in there. Android
 * calls its version 0.9.
 */
internal actual fun whyNoIroh(): String? {
    val version = System.getProperty("java.specification.version")
    val tooOld = !isAndroid && version.substringBefore('.').toInt() < 21
    return if (tooOld) "it needs Java 21, and this app runs on Java $version" else null
}
