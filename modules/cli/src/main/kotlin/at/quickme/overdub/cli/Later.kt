package at.quickme.overdub.cli

/**
 * What a save changed but a running app may not show, see `Later.kt` of the compiler. Its report
 * names all of that since the installed app, so only what an earlier save did not have is worth a
 * word.
 *
 * @property past what was true, until a part of the UI started anew
 * @property isAnew whether a part of the UI is not as in the installed app. It starts anew once
 *   more on the way back, and then it remembers nothing old.
 */
internal class Later
private constructor(
    private val notes: Set<Note>,
    private val past: Set<Note> = emptySet(),
    private val isAnew: Boolean = false,
) {
    private data class Note(val kind: String, val name: String, val hash: String) {
        /** Other code can call the same function now. That is no new edit. */
        val edit
            get() = if (kind == "start") copy(kind = "used") else this
    }

    /** What is here and not in [before], which the app shows already. */
    fun since(before: Later): Later {
        // A NavHost that is new has no page open.
        val hosts = before.notes.filter { it.kind == ROUTES }.map { it.name }
        val known = (before.notes + before.past).mapTo(HashSet()) { it.edit }
        return Later(
            notes.filterTo(LinkedHashSet()) {
                it.edit !in known &&
                    (it.kind != ROUTES || it.name in hosts) &&
                    (it.kind != STATE || !before.isAnew)
            }
        )
    }

    /** After an edit was undone, nobody has to hear of it again. Only routes count as they are. */
    fun after(before: Later) =
        Later(notes, past + (before.notes + before.past).filter { it.kind != ROUTES }, isAnew)

    private fun namesOf(kind: String) =
        notes
            .filter { it.kind == kind }
            .map { it.name }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(limit = NAMES)

    private val missing = namesOf("start")

    private val others =
        listOfNotNull(
            namesOf("used")?.let { "if the app has already used $it, build and start it again" },
            namesOf("viewModel")?.let { "existing objects of $it keep their values" },
            namesOf(STATE)?.let { "what $it remembered stays as it is" },
            namesOf(ROUTES)?.let { "new routes in $it, so NavHost shows its start page" },
        )

    /** Goes on after "on the screen". */
    val text =
        missing?.let { ", except $it: build and start the app again" }.orEmpty() +
            others.joinToString("") { "; $it" }

    /** Whole sentences for the controls in the app, which are small. */
    val sentences =
        (listOfNotNull(missing?.let { "Not shown yet: $it. Build and start the app again." }) +
                others.map { it.replaceFirstChar(Char::uppercase) + "." })
            .joinToString("\n")

    companion object {
        private const val ROUTES = "routes"
        private const val STATE = "state"
        private const val NAMES = 4
        private const val LONGEST_NAME = 60
        val NOTHING = Later(emptySet())

        fun of(report: String): Later {
            val all =
                report
                    .lineSequence()
                    .filter { it.startsWith("later: ") }
                    .map { it.removePrefix("later: ").split('\t') }
                    .filter { it.size == 3 }
                    .map { (kind, name, hash) -> Note(kind, name.take(LONGEST_NAME), hash) }
            val (past, notes) = all.partition { it.kind.startsWith('-') }
            return Later(
                notes.toSet(),
                past.mapTo(LinkedHashSet()) { it.copy(kind = it.kind.drop(1)) },
                isAnew = past.any { it.name.isEmpty() },
            )
        }
    }
}
