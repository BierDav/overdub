package at.quickme.overdub.dev

internal actual class Way actual constructor(key: String, onChange: () -> Unit) {
    actual val address = "127.0.0.1:${portOf(key)}"

    actual fun close() = Unit
}
