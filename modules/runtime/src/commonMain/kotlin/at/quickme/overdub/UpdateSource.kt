package at.quickme.overdub

/**
 * Nobody can say whether there is an update, as the message explains.
 *
 * @property kind [OFFLINE][UpdateEvent.Kind.OFFLINE] if the server cannot be reached or says
 *   nothing useful
 */
internal class NoAnswer(
    text: String,
    answer: Answer? = null,
    val kind: UpdateEvent.Kind = UpdateEvent.Kind.OFFLINE,
) : Exception(text + answer?.run { ": $status" }.orEmpty())

/**
 * What the app tells a deployment server must not be readable on the way. Addresses of this
 * computer are for tests, the last one is how an Android emulator calls it.
 */
internal fun isPrivate(server: String): Boolean {
    if (server.startsWith("https://", ignoreCase = true)) return true
    if (!server.startsWith("http://", ignoreCase = true)) return false
    val host = server.drop("http://".length).substringBefore('/')
    return Regex("(localhost|127\\.0\\.0\\.1|\\[::1]|10\\.0\\.2\\.2)(:[0-9]+)?").matches(host)
}

/** One HTTP check. The store commits [Download.latest] only after accepting the update. */
internal class UpdateSource(
    private val host: OverdubHost,
    private val report: (groups: Set<String>) -> Reports.Sent,
    private val arrived: (Reports.Sent) -> Unit,
) {
    class Download(
        val body: ByteArray,
        val latest: String?,
        val piece: (String) -> ByteArray? = { null },
    )

    /** Null if there is nothing new. Throws [NoAnswer]. */
    fun fetch(server: String, groups: Set<String>, saved: String?): Download? {
        val build = "$server/${host.hostId}"
        if (host.updateTarget != host.hostId) {
            // Only a missing exact file permits falling back to a family preview or rollout.
            val key = digest(build.encodeToByteArray()) + " "
            val tag = saved?.takeIf { it.startsWith(key) }?.removePrefix(key)
            val current = ask("$build/current.ovd", tag = tag)
            when {
                current == null -> throw NoAnswer("no answer from the server", null)
                current.isMissing -> Unit
                current.status == Answer.UNCHANGED -> return null
                current.status == Answer.OK -> {
                    val etag = current.tag?.takeIf { it.none { c -> c == '\n' || c == '\r' } }
                    return Download(current.body, etag?.let { key + it })
                }
                else -> throw NoAnswer("no answer from the server", current)
            }
        }
        var directory = "$server/${host.updateTarget}"
        val latest = ask("$directory/latest")
        var name = latest?.text
        // Later servers can offer more after it, for later versions of the app.
        if (name == Reports.CHECK_IN || name?.startsWith("${Reports.CHECK_IN} ") == true) {
            directory = build
            name = checkIn("$directory/check-in", groups)
        } else if (latest == null || latest.status != Answer.OK && !latest.isMissing)
            throw NoAnswer("no answer from the server", latest)
        if (name.isNullOrEmpty() || name == saved) return null
        if (!NAME.matches(name)) throw NoAnswer("the answer of the server is no update", null)
        val answer = ask("$directory/$name")
        if (answer?.status != Answer.OK)
            throw NoAnswer("the update could not be downloaded", answer)
        return Download(answer.body, name) { hash ->
            val path =
                if (hash == host.inventoryHash) "$build/inventory" else "$directory/$hash.part"
            ask(path)?.takeIf { it.status == Answer.OK }?.body
        }
    }

    private fun checkIn(address: String, groups: Set<String>): String? {
        val sent = report(groups)
        val answer = ask(address, sent.text.encodeToByteArray())
        val name = answer?.text ?: throw NoAnswer("the server did not take the check-in", answer)
        // A login page is no receipt. Keep the report until the server acknowledges it.
        if (name.isEmpty() || NAME.matches(name)) arrived(sent)
        return name
    }

    private companion object {
        val NAME = Regex("[0-9a-f]{32}\\.ovd")
    }
}
