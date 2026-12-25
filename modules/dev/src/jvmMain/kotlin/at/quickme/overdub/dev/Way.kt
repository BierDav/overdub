package at.quickme.overdub.dev

/** Android and the desktop run the same classes. */
internal actual class Way actual constructor(key: String, onChange: () -> Unit) {
    private val cable =
        if (System.getProperty("java.vm.name") == "Dalvik") Cable(portOf(key), onChange) else null

    actual val address = cable?.address ?: "127.0.0.1:${portOf(key)}"

    actual fun close() {
        cable?.close()
    }
}
