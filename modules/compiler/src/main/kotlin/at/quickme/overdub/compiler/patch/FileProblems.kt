package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.host.ResourceCalls
import at.quickme.overdub.compiler.parts.Part

/**
 * Finds the code of the app that would go past an update and still use a file of the installed app.
 * The file and the code can be in different modules.
 *
 * @param parts all modules of the app that updates can change
 */
internal class FileProblems(parts: List<Part>) {
    private val modules = parts.mapNotNull { p -> p.resources?.let { p to it } }

    /** Why there can be no update. */
    fun find(): List<String> {
        val result = LinkedHashSet<String>()
        for ((user, resources) in modules) {
            val uses = resources.uses
            fun refuse(place: String, reason: String, wanted: (Part, PatchFile) -> Boolean) {
                for ((owner, _) in modules) for ((isRemoved, files) in
                    owner.files.filter { wanted(owner, it) }.groupBy { it.isRemoved }) {
                    val names =
                        files.take(NAMES).joinToString { it.label } +
                            if (files.size > NAMES) " and ${files.size - NAMES} more" else ""
                    val of = if (owner === user) "" else " of ${nameOf(owner)}"
                    val at = if (user.exports.name == "") place else "$place in ${nameOf(user)}"
                    val what = if (isRemoved) "was removed" else "changed or is new"
                    result += "file $names$of $what, but $at $reason. ${Resources.WAY_OUT}"
                }
            }
            uses.ownReader?.let {
                refuse(it, "uses a ResourceReader itself, which does not know updates") { _, _ ->
                    true
                }
            }
            for (a in uses.addresses) refuse(
                a.place,
                "asks for an address with getUri, and whoever opens that, such as a player or a " +
                    "web view, only finds the file of the installed app. Read it with Res.readBytes",
            ) { _, file ->
                a.leadsTo(file.path)
            }
            for (g in uses.gifts) refuse(
                g.place,
                "gives it to ${g.to}, which updates do not reach and which reads only the files " +
                    "of the installed app",
            ) { owner, file ->
                owner.resources?.carried.orEmpty().any {
                    (g.accessors?.contains(it.name) ?: (g.type == RESOURCE || g.type == it.type)) &&
                        (file.path in it.paths || file.name in it.paths)
                }
            }
        }
        return result.toList() + samePlaces()
    }

    /** The app can only have one file with a path. */
    private fun samePlaces(): List<String> =
        modules
            .filter { (_, it) -> it.root != "" }
            .groupBy { (_, it) -> it.root }
            .filterValues { all ->
                all.size > 1 && all.any { (p, _) -> p.files.isNotEmpty() || p.texts.isNotEmpty() }
            }
            .map { (root, all) ->
                val who = all.joinToString(" and ") { (p, _) -> nameOf(p) }
                val what =
                    all.flatMap { (p, _) -> p.files.map { it.label } }.firstOrNull() ?: "a text"
                "$what changed, but $who both have their files in $root, and the app can only use " +
                    "those of one. Give them different packages: compose.resources { " +
                    "packageOfResClass = \"…\" }, and make a new store build"
            }

    /** What modules without the plugin still show as before. */
    fun notes(): List<String> = modules.flatMap { (p, it) ->
        // nobody tells the module that starts the app who uses it, such as one for Android
        val who =
            if (p.exports.name == "") "Res is public, and code outside of this module"
            else if (p.users.isEmpty()) null
            else
                "Res of ${nameOf(p)} is public, and code without the plugin in " +
                    p.users.joinToString()
        fun note(what: String, files: List<String>) =
            who?.takeIf { files.isNotEmpty() }?.let { w -> "$w $what " + files.joinToString() }
        listOfNotNull(
            note("still shows the old", it.stale),
            // The accessor leads there, and the installed app has no such file.
            note("fails when it needs the new", it.missing),
        )
    }

    private fun nameOf(p: Part) =
        if (p.exports.name == "") "the module that starts the app"
        else "the module '${p.exports.name}'"

    private companion object {
        /** How many files a message names. */
        const val NAMES = 3
        const val RESOURCE = "${ResourceCalls.COMPOSE_RESOURCES}.Resource"
    }
}
