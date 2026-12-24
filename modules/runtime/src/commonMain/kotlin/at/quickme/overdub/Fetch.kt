package at.quickme.overdub

/** What a web server said. */
internal class Answer(val status: Int, val body: ByteArray) {
    /** Null if the server has nothing to say. */
    val text: String?
        get() = if (status == OK) body.decodeToString().trim() else null

    companion object {
        const val OK = 200
        const val NOT_FOUND = 404
    }
}

/** Sends [body], or only asks if there is none. Null if there is no answer. */
internal expect fun ask(url: String, body: ByteArray? = null): Answer?

/**
 * The body of the answer of a web server, null if there is none or it is not a success. Public for
 * hot reload only.
 */
fun overdubFetch(url: String): ByteArray? = ask(url)?.takeIf { it.status == Answer.OK }?.body
