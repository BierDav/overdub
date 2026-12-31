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

    private val lostAnywhere = modules.flatMapTo(LinkedHashSet()) { (_, it) -> it.uses.lost }

    private fun FileUses.allGifts() =
        gifts +
            unknown.flatMap { (to, place) ->
                lostAnywhere.map { (type, accessors) -> FileUses.Gift(type, accessors, to, place) }
            }

    /** Why there can be no update. */
    fun find(): List<String> {
        val result = LinkedHashSet<String>()
        for ((user, resources) in modules) {
            val uses = resources.uses
            fun refuse(place: String, reason: String, wanted: (Part, PatchFile) -> Boolean) {
                for ((owner, _) in modules) for ((isRemoved, files) in
                    owner.files.filter { wanted(owner, it) }.groupBy { it.isRemoved }) {
                    val names = names(files.map { it.label })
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
            for (g in uses.allGifts()) refuse(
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
        return result.toList() + usedWithoutPlugin() + samePlaces()
    }

    /** The installed accessors lead to the files of the installed app. */
    private fun usedWithoutPlugin(): List<String> = modules.mapNotNull { (p, it) ->
        val files = (it.stale + it.missing).distinct()
        if (p.users.isEmpty() || files.isEmpty()) return@mapNotNull null
        "file ${names(files)} of ${nameOf(p)} changed or is new, but its Res is public, and " +
            "${p.users.joinToString { u -> if ("'" in u) u else "'$u'" }} can use it without the " +
            "plugin and would keep the old version. Apply the plugin at.quickme.overdub there, " +
            "too, or make Res internal, and make a new store build"
    }

    private fun names(files: List<String>) =
        files.take(NAMES).joinToString() +
            if (files.size > NAMES) " and ${files.size - NAMES} more" else ""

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

    /**
     * What code outside of the module that starts the app still shows as before, such as in one for
     * Android. Nobody tells that module who uses it.
     */
    fun notes(): List<String> =
        modules
            .filter { (p, _) -> p.exports.name == "" }
            .flatMap { (_, it) ->
                fun note(what: String, files: List<String>) =
                    files
                        .takeIf { it.isNotEmpty() }
                        ?.let {
                            "Res is public, and code outside of this module $what ${it.joinToString()}"
                        }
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
