package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.compiler.patch.anon

/**
 * A compatible app can have other bodies in entries we can replace. Its libraries, module builds,
 * layouts, initializers, Compose slots and everything that stays native must agree. Native call
 * numbers can move. The linker will look those up by symbol on the phone.
 */
internal fun OverdubExtension.inventory(
    lines: List<String>,
    libraries: List<String>,
    items: List<Item>,
    problems: Map<Any, String?>,
): String {
    val replaceable =
        items
            .filter {
                it.id >= 0 &&
                    it.fn != null &&
                    it.why == null &&
                    !kept(it.owner) &&
                    !anon(it.fn.returnType) &&
                    problems[checkNotNull(it.g)] == null
            }
            .associateBy { it.id }
    val shape = lines.mapNotNull { line ->
        when (line.substringBefore('\t')) {
            // k aggregates body hashes by file, d locates a numbered native dispatcher.
            "k",
            "d",
            "N",
            "n" -> null
            "F" -> {
                val p = line.split('\t')
                if (p[1].toInt() in replaceable) "F\t${p[1]}\t*\t${p[3]}" else line
            }
            else -> line
        }
    }
    val family = "u" + Manifest.idOf(shape, libraries + checkNotNull(o["universal"]))
    return buildString {
        appendLine("$family " + replaceable.keys.joinToString(","))
        appendLine(replaceable.values.joinToString(",") { it.hash })
        for (line in lines) if (line.startsWith("N\t") || line.startsWith("n\t")) {
            val p = line.split('\t')
            appendLine("${sha(p[2])} ${p[1]}")
        }
    }
}
