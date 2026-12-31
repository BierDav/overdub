package at.quickme.overdub

/** What a web server said. */
internal class Answer(val status: Int, val body: ByteArray, val tag: String? = null) {
    /** Null if the server has nothing to say. */
    val text: String?
        get() = if (status == OK) body.decodeToString().trim() else null

    /**
     * Object storage such as S3 says 403 for a file that is not there, unless everybody may list
     * all files.
     */
    val isMissing: Boolean
        get() = status == NOT_FOUND || status == FORBIDDEN || status == GONE

    companion object {
        const val OK = 200
        const val UNCHANGED = 304
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val GONE = 410

        /** Our own answer if the body has more than [LIMIT]. */
        const val TOO_LARGE = 413

        /**
         * Every answer has to fit into memory. Without a limit, whoever controls the server could
         * end the app at every start. `overdub publish` refuses larger updates.
         */
        const val LIMIT = 64 * 1024 * 1024
    }
}

/** Sends [body], or only asks if there is none. Null if there is no answer. */
internal expect fun ask(url: String, body: ByteArray? = null, tag: String? = null): Answer?

internal expect fun inBackground(delayMillis: Int = 0, work: () -> Unit)

/**
 * Calls [work] on the main thread as soon as that has done what it does now. Does nothing where a
 * process has a UI from the start: on the desktop.
 */
internal expect fun onceStarted(work: () -> Unit)
