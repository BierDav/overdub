package at.quickme.overdub

/** What a web server said. */
internal class Answer(val status: Int, val body: ByteArray, val tag: String? = null) {
    /** Null if the server has nothing to say. */
    val text: String?
        get() = if (status == OK) body.decodeToString().trim() else null

    companion object {
        const val OK = 200
        const val UNCHANGED = 304
        const val NOT_FOUND = 404
    }
}

/** Sends [body], or only asks if there is none. Null if there is no answer. */
internal expect fun ask(url: String, body: ByteArray? = null, tag: String? = null): Answer?

internal expect fun inBackground(work: () -> Unit)
