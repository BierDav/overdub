package at.quickme.overdub

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * What an app tells a deployment server, and only if that asks for it: `latest` then says
 * [CHECK_IN] instead of the name of an update.
 *
 * The files stay until the server has them:
 * - `id`: a random name for this installation, which survives new versions of the app
 * - `failed`: the number of the update that the app went back from
 * - `crash`: the number of an update, and where it crashed last
 * - `signals`: lines like `<number or -> <count> <name>`
 */
internal class Reports(private val folder: Folder) {
    private val processes = folder.processes

    /** What the files had in them, to keep what came later. */
    class Sent(
        val text: String,
        val signals: Map<String, Int>,
        val failed: String?,
        val crash: String?,
    )

    fun failed(update: Long) {
        folder.write(FAILED, "$update".encodeToByteArray())
    }

    fun crash(update: Long, exception: Throwable) {
        folder.write(CRASH, "$update\n${CrashTrace.describe(exception)}".encodeToByteArray())
    }

    /** @return false if that is no name */
    fun signal(update: Long?, name: String): Boolean {
        if (!WORD.matches(name)) return false
        val key = "${update ?: "-"} $name"
        change { if (key in it || it.size < MAX_SIGNALS) it + (key to (it[key] ?: 0) + 1) else it }
        return true
    }

    /**
     * One thing in every line. The server ignores what it does not know, so later versions can say
     * more. The crash is the last one, because it has many lines.
     *
     * @return null if this installation cannot keep its [ID]
     */
    fun checkIn(running: Current?, groups: Set<String>): Sent? {
        val id = id() ?: return null
        val signals = processes.oneAtATime { signals() }
        val failed = text(FAILED)
        val crash = text(CRASH)
        val text = buildString {
            appendLine(CHECK_IN)
            appendLine("id $id")
            appendLine("platform $PLATFORM")
            if (running != null)
                appendLine(
                    "running ${TrustedKeys.numberOf(running.number)} ${if (running.worked) "worked" else "new"}"
                )
            groups.filter(WORD::matches).forEach { appendLine("group $it") }
            for ((key, count) in signals) appendLine(
                "signal ${key.substringBefore(' ')} $count ${key.substringAfter(' ')}"
            )
            failed?.let { appendLine("failed $it") }
            crash?.let { append("crash $it") }
        }
        return Sent(text, signals, failed, crash)
    }

    fun arrived(sent: Sent) {
        processes.oneAtATime {
            if (text(FAILED) == sent.failed) folder.delete(FAILED)
            if (text(CRASH) == sent.crash) folder.delete(CRASH)
        }
        if (sent.signals.isNotEmpty())
            change { now ->
                now.mapValues { (key, count) -> count - (sent.signals[key] ?: 0) }
                    .filterValues { it > 0 }
            }
    }

    @OptIn(ExperimentalUuidApi::class)
    private fun id(): String? = processes.oneAtATime {
        text(ID) ?: Uuid.random().toHexString().takeIf { folder.write(ID, it.encodeToByteArray()) }
    }

    private fun text(name: String) =
        try {
            folder.read(name)?.decodeToString()?.takeIf { it.isNotEmpty() }
        } catch (_: Unreadable) {
            null
        }

    private fun signals(): Map<String, Int> =
        text(SIGNALS).orEmpty().lines().mapNotNull(::signal).toMap()

    private fun signal(line: String): Pair<String, Int>? {
        val parts = line.split(' ')
        return if (parts.size == 3) parts[1].toIntOrNull()?.let { "${parts[0]} ${parts[2]}" to it }
        else null
    }

    private fun change(edit: (Map<String, Int>) -> Map<String, Int>) = processes.oneAtATime {
        val lines =
            edit(signals()).map { (key, count) ->
                "${key.substringBefore(' ')} $count ${key.substringAfter(' ')}"
            }
        folder.write(SIGNALS, lines.joinToString("\n").encodeToByteArray())
    }

    companion object {
        /** With the version of what the app says. */
        const val CHECK_IN = "check-in 1"

        const val ID = "id"
        private const val FAILED = "failed"
        private const val CRASH = "crash"
        private const val SIGNALS = "signals"
        val FILES = setOf(ID, FAILED, CRASH, SIGNALS)

        private const val MAX_SIGNALS = 50
        private val WORD = Regex("[a-z0-9][a-z0-9-]{0,39}")
    }
}

internal expect val PLATFORM: String
