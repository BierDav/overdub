package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.ModuleState

/**
 * An app can have only one class with a name, also if two of its modules have one. On the JVM that
 * includes the class that holds the functions of a file. With Native it is true for every function:
 * Kotlin takes one of them for all callers, and which one depends on the order of the libraries. So
 * nobody can say what a change in one of them would do.
 *
 * Something that moves from one module to another one is fine: the app never has two of it.
 *
 * @param modules with the one that starts the app
 */
internal class Clashes(private val modules: List<Part>) {
    private val names =
        modules.flatMapTo(LinkedHashSet()) { it.content.keys }.filter(ModuleState::isForWholeApp)

    private fun having(name: String, version: (Content) -> String?) = modules.filter { p ->
        p.content[name]?.let(version) != null
    }

    /** What two modules of the installed app have, with their names. */
    val installed: Map<String, String> =
        names
            .map { it to having(it, Content::old) }
            .filter { it.second.size > 1 }
            .associate { (name, all) ->
                name to bothHave(all, name)
            }

    /** Why such a change cannot be in the update. */
    fun changes(): List<String> = names.mapNotNull { name ->
        val all = modules.filter { name in it.content }
        val isTwice = name in installed || having(name, Content::now).size > 1
        if (isTwice && all.any { it.content.getValue(name).isDifferent })
            "${bothHave(all, name)}, and the app can only use one of them. Rename the other one"
        else null
    }

    private fun bothHave(all: List<Part>, name: String): String {
        val who =
            all.joinToString(" and ") {
                val module = it.exports.name
                if (module == "") "the module that starts the app" else "'$module'"
            }
        return "$who both have the $name"
    }
}
