package at.quickme.overdub.dev

/** The official library of iroh, as far as hot reload needs it. All of it can throw [Gone]. */
internal expect class Iroh() {
    /** @param key the public key of the computer. It also is its address, wherever it is. */
    suspend fun connect(key: String, address: String, protocol: String = PROTOCOL): Connected

    fun close()
}

/** Why iroh cannot run here, or null. Only this may be called then, and nothing of [Iroh]. */
internal expect fun whyNoIroh(): String?

internal expect class Connected {
    suspend fun ask(question: ByteArray): Reply

    fun close()
}

internal expect class Reply {
    /** The next piece, empty at the end. */
    suspend fun read(): ByteArray
}

/** There is no way to the computer, or not any more. */
internal class Gone(message: String?, cause: Exception? = null) : Exception(message, cause)
