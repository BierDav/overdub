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
internal class Clashes(modules: List<Part>) {
    /** Something of [module], [kind] is its name in [Part.content]. */
    private class Owned(val module: Part, val kind: String, val content: Content)

    private val all: Map<String, List<Owned>> =
        modules
            .flatMap { p ->
                p.content.filterKeys(ModuleState::isForWholeApp).map { (kind, content) ->
                    Owned(p, kind, content)
                }
            }
            .groupBy { ModuleState.inApp(it.kind) }
            .filterValues { some -> some.distinctBy { it.module }.size > 1 }

    private fun isTwice(some: List<Owned>, version: (Content) -> String?) =
        some.filter { version(it.content) != null }.distinctBy { it.module }.size > 1

    /** What two modules of the installed app have, by [ModuleState.inApp]. */
    val installed: Map<String, String> =
        all.filterValues { isTwice(it, Content::old) }.mapValues { bothHave(it.value) }

    /**
     * Those of [installed] that are a class in one module and a file with functions in the other,
     * by the full name of the class. The two have nothing in common, so an update must not use
     * anything of them.
     */
    val mixed: Map<String, String> =
        installed
            .filterKeys { name -> all.getValue(name).distinctBy { it.kind }.size > 1 }
            .mapKeys { it.key.substringAfterLast(' ') }

    /** Why such a change cannot be in the update. */
    fun changes(): List<String> =
        all.values.mapNotNull { some ->
            val isTwice = isTwice(some, Content::old) || isTwice(some, Content::now)
            if (isTwice && some.any { it.content.isDifferent })
                "${bothHave(some)}, and the app can only use one of them. Rename the other one"
            else null
        }

    private fun bothHave(some: List<Owned>): String {
        val all = some.map { it.module }.distinct()
        val kinds = some.map { it.kind }.distinct()
        val name = kinds.singleOrNull() ?: ModuleState.inApp(kinds.first())
        val who =
            all.joinToString(" and ") {
                val module = it.exports.name
                if (module == "") "the module that starts the app" else "'$module'"
            }
        return "$who both have the $name"
    }
}
