package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.codegen.Keys

/**
 * An app can have only one class with a name, also if two of its modules have one. With Native that
 * is true for functions as well: Kotlin takes one of them for all callers, and which one depends on
 * the order of the libraries. So nobody can say what a change in one of them would do.
 *
 * @param own functions outside of classes in the module that starts the app, and whether they are
 *   others than in the installed app
 * @return why such a change cannot be in the update
 */
internal fun clashes(parts: List<Part>, own: Map<String, Boolean>, jvm: Boolean): List<String> {
    val modules = LinkedHashMap<String, ArrayList<String>>()
    val different = HashSet<String>()
    fun add(name: String, module: String, isDifferent: Boolean) {
        modules.getOrPut(name) { ArrayList() }.add(module)
        if (isDifferent) different.add(name)
    }
    if (!jvm) for ((name, isDifferent) in own) add(name, "", isDifferent)
    for (p in parts) {
        val functions = p.exports.functions.keys + p.shipped.functions.keys
        val changed = functions.filterTo(HashSet(), p::isDifferent)
        for (c in p.exports.classes.keys) {
            val name = c.removeSuffix("'")
            add(
                "the class $name",
                p.exports.name,
                c != name || changed.any { it.startsWith("$name.") },
            )
        }
        if (!jvm) for (f in functions) if (f.isForWholeApp()) add(f, p.exports.name, f in changed)
    }
    return modules
        .filter { (name, all) -> all.size > 1 && name in different }
        .map { (name, all) ->
            val who =
                all.joinToString(" and ") {
                    if (it == "") "the module that starts the app" else "'$it'"
                }
            "$who both have $name, and the app can only use one of them. Rename the other one"
        }
}

private fun Part.isDifferent(function: String): Boolean {
    val old = shipped.functions[function] ?: return true
    val now = exports.functions[function] ?: return true
    return old.sig != now.sig ||
        old.content != now.content ||
        isPatched(function, null) ||
        isDirect(function, null)
}

/** Not a member of a class, and none that Kotlin or Overdub keep apart. */
private fun String.isForWholeApp() =
    Keys.isOwn(this) && ".kt/" !in this && ':' !in substringBefore('/')
