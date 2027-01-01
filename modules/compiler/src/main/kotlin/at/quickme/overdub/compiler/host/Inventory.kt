package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.Annotations
import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.compiler.patch.anon
import at.quickme.overdub.op.inventoryFile
import java.security.MessageDigest
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction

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
    shapes: Map<String, String>,
): Pair<String, String> {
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
    val annotated =
        lines.filter { it.startsWith("b\t") }.mapTo(HashSet()) { it.substringAfterLast('\t') }
    val shape = lines.mapNotNull { line ->
        // k aggregates bodies, d maps call numbers to dispatchers. Both vary across builds.
        when (line.substringBefore('\t')) {
            "k",
            "d",
            "m", // included in original order below, because module numbers are positional
            "N",
            "n" -> null
            "C" -> {
                val key = line.substringAfterLast('\t')
                shapes[key]?.let { "C\t$it\t$key" } ?: line
            }
            // Only where a change is refused. Otherwise one more function would be another family.
            "g" -> {
                val p = line.split('\t')
                val isRead =
                    if (p[3].startsWith(Annotations.FILE)) p[2] != "" else p[3] in annotated
                line.substringBeforeLast('\t').takeIf {
                    isRead || Annotations.TRANSIENT in p[1].split(' ')
                }
            }
            "O" -> line.takeUnless { it.endsWith('\t') }
            "F" -> {
                val p = line.split('\t')
                val id = p[1].toInt()
                val item = replaceable[id]
                when {
                    item == null -> "F\t${id >= 0}\t${shapes[p[3]] ?: p[2]}\t${p[3]}"
                    // A default getter can have the same native thunk as a custom one but
                    // no replaceable entry. References to it would bypass the new getter.
                    (item.fn as? IrSimpleFunction)?.correspondingPropertySymbol != null ->
                        "accessor\t${p[3]}"
                    item.fn?.name?.asString() == "main" -> "main\t${p[3]}"
                    // Ordinary functions have symbolic entries. Layout, initialization,
                    // virtual dispatch and composition contracts are checked separately.
                    else -> null
                }
            }
            else -> line
        }
    }
    val option = checkNotNull(o["universal"])
    val dependencies = libraries.map { line ->
        if (line.matches(Regex("[^: ]+:[^: ]+:[^: ]+ jar=[0-9a-f]{64}")))
            line.substringBeforeLast(':') + " jar=" + line.substringAfter(" jar=")
        else line
    }
    val family =
        "u" +
            Manifest.idOf(
                shape.sorted() + lines.filter { it.startsWith("m\t") },
                dependencies + option.substringAfter(' '),
            )
    val data = inventoryFile(family, lines, replaceable.keys, ::sha)
    val digest = MessageDigest.getInstance("SHA-256").digest(data.encodeToByteArray()).toHexString()
    val storage = option.substringBefore(' ')
    val header = "$family $storage $digest " + replaceable.keys.joinToString(",")
    return header to if (storage == "embed") data else "@$family $digest"
}
