package at.quickme.overdub.cli

import kotlinx.serialization.json.JsonObject

/**
 * What became of an update in an app, see `Outcome.kt` of `overdub-dev`. The terminal and the
 * history for agents say the same.
 *
 * @property build the first line of the question with which the app got the update
 * @property update its hash
 */
internal class Outcome
private constructor(
    val build: String,
    val update: Int,
    private val name: String,
    private val reason: String,
) {
    val isShown = name == "shown" || name == "restarted"

    val event =
        when (name) {
            "restarted" -> "shown"
            "restored",
            "base_restored" -> "crashed"
            // as in the history of a paired app
            "needs_build" -> "requires_build"
            else -> name
        }

    /** Only the time says more about one that is shown. */
    val text
        get() =
            when (event) {
                "refused" -> "refused, the version before stays"
                "requires_build" -> "needs a new build, the version before stays"
                "crashed" ->
                    if (name == "crashed")
                        "crashed, and no earlier version works. Start the app again"
                    else "crashed, an earlier version is back"
                else -> "on the screen"
            } +
                when {
                    reason.isEmpty() -> ""
                    event == "crashed" -> ":\n$reason"
                    else -> ": $reason"
                }

    fun details(revision: String?, later: String): JsonObject =
        obj(
            "revision" to revision,
            "build" to build.substringAfter(':'),
            "restored" to if (event == "crashed") name != "crashed" else null,
            "reason" to reason.ifEmpty { null },
            "notes" to later.ifEmpty { null },
        )

    companion object {
        const val QUESTION = "result/1"
        private val NAMES =
            setOf(
                "shown",
                "restarted",
                "refused",
                "needs_build",
                "restored",
                "base_restored",
                "crashed",
            )

        /** Null for one that a newer app may have. */
        fun of(question: String): Outcome? {
            val lines = question.split('\n', limit = 5)
            if (lines.size < 5 || lines[3] !in NAMES) return null
            val update = lines[2].toIntOrNull() ?: return null
            // It goes to a terminal, which could take them for commands.
            val reason = lines[4].filter { it == '\n' || !it.isISOControl() }.trim()
            return Outcome(lines[1], update, lines[3], reason)
        }
    }
}
