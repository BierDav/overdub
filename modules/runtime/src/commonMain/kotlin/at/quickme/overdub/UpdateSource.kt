package at.quickme.overdub

/** One HTTP check. The store commits [Download.latest] only after accepting the update. */
internal class UpdateSource(
    private val host: OverdubHost,
    private val reports: Reports,
    private val running: () -> Current?,
    private val arrived: (Reports.Sent) -> Unit,
    private val offline: (String, Answer?) -> Unit,
) {
    class Download(
        val body: ByteArray,
        val latest: String?,
        val piece: (String) -> ByteArray? = { null },
    )

    fun fetch(server: String, groups: Set<String>, saved: String?): Download? {
        val build = "$server/${host.hostId}"
        if (host.updateTarget != host.hostId) {
            // Only a missing exact file permits falling back to a family preview or rollout.
            val key = digest(build.encodeToByteArray()) + " "
            val tag = saved?.takeIf { it.startsWith(key) }?.removePrefix(key)
            val current = ask("$build/current.ovd", tag = tag)
            when (current?.status) {
                Answer.NOT_FOUND -> Unit
                Answer.UNCHANGED -> return null
                Answer.OK -> {
                    val etag = current.tag?.takeIf { it.none { c -> c == '\n' || c == '\r' } }
                    return Download(current.body, etag?.let { key + it })
                }
                else -> return failed("no answer from the server", current)
            }
        }
        var directory = "$server/${host.updateTarget}"
        val latest = ask("$directory/latest")
        var name = latest?.text
        if (name == Reports.CHECK_IN) {
            directory = build
            name = checkIn("$directory/check-in", groups)
        } else if (latest == null || latest.status !in setOf(Answer.OK, Answer.NOT_FOUND))
            return failed("no answer from the server", latest)
        if (name.isNullOrEmpty() || name == saved) return null
        if (!NAME.matches(name)) return failed("the answer of the server is no update", null)
        val answer = ask("$directory/$name")
        if (answer?.status != Answer.OK) return failed("the update could not be downloaded", answer)
        return Download(answer.body, name) { hash ->
            val path =
                if (hash == host.inventoryHash) "$build/inventory" else "$directory/$hash.part"
            ask(path)?.takeIf { it.status == Answer.OK }?.body
        }
    }

    private fun failed(text: String, answer: Answer?): Download? {
        offline(text, answer)
        return null
    }

    private fun checkIn(address: String, groups: Set<String>): String? {
        val sent = reports.checkIn(running(), groups) ?: return null
        val answer = ask(address, sent.text.encodeToByteArray())
        val name = answer?.text
        if (name == null) offline("the server did not take the check-in", answer)
        // A login page is no receipt. Keep the report until the server acknowledges it.
        else if (name.isEmpty() || NAME.matches(name)) arrived(sent)
        return name
    }

    private companion object {
        val NAME = Regex("[0-9a-f]{32}\\.ovd")
    }
}
