@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Native
import at.quickme.overdub.compiler.parts.Others
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.hostOf
import at.quickme.overdub.compiler.parts.isForOthers
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*

/** The other modules that updates can change, from the view of a store build. */
internal class Neighbors(others: Others, private val g: Gen, context: IrPluginContext) {
    private val byName = others.parts.associateBy { it.exports.name }

    private val direct = LinkedHashMap<Part, IrClass>()

    init {
        // the app may not have the others, and then their objects are not there either
        for (p in others.parts) if (!p.isCompileOnly) context.hostOf(p)?.let { direct[p] = it }
    }

    /** The host objects of the modules that this one is compiled against. */
    val hosts: List<IrClass>
        get() = direct.values.toList()

    /** All modules that an update can reach from this one. */
    val uses: List<Part> = run {
        val found = LinkedHashSet<Part>()
        val open = ArrayDeque(direct.keys)
        while (open.isNotEmpty()) {
            val p = open.removeFirst()
            if (found.add(p)) p.installed.uses.keys.mapNotNullTo(open, byName::get)
        }
        found.sortedBy { it.exports.name }
    }

    val compileOnly = others.parts.filter { it.isCompileOnly }

    /** The others are behind a module without the plugin. */
    val cutOff: List<Part> = others.parts - uses.toSet() - compileOnly.toSet()

    private val offered = (uses + compileOnly).map { it.offered.toHashSet() }

    /**
     * Removes the entry points that another module has already. One for something of this module
     * stays: a class can be in both, and only the module that has an entry point opens what is
     * private for it. The app loads one of the two classes, and that can be ours.
     *
     * A bridge class stays together with everything that needs an object of it, unless one module
     * has all of that already: its counterpart in another module is a different class.
     */
    fun leaveOut(natives: MutableCollection<Native>) {
        val needed =
            natives
                .groupBy(::bridgeOf)
                .filter { (bridge, all) ->
                    bridge != null && offered.none { o -> all.all { it.key in o } }
                }
                .keys
        natives.removeIf { n ->
            offered.any { n.key in it } &&
                !isOwn(n) &&
                bridgeOf(n).let { it == null || it !in needed }
        }
    }

    private fun bridgeOf(n: Native): String? =
        when (n.kind) {
            "bridge" -> n.key.substringBefore('#')
            "superB",
            "protB" -> n.extra as String
            else -> null
        }

    private fun isOwn(n: Native) = (n.target as? IrDeclaration)?.let(g::isApp) == true

    /**
     * Whether only this module may use the entry point. Two modules can each have an internal
     * function with the same name.
     */
    fun isHidden(n: Native): Boolean =
        n.kind == "touch" || mentioned(n).any { g.isApp(it) && !it.isForOthers() }

    private fun mentioned(n: Native): List<IrDeclaration> {
        val types = (listOf(n.target, n.extra) + n.targs).filterIsInstance<IrType>()
        val bridge = n.extra as? Pair<*, *>
        val classes = listOf(bridge?.first, n.extra) + (bridge?.second as? List<*>).orEmpty()
        return listOfNotNull(n.target as? IrDeclaration, n.sup?.owner) +
            classes.filterIsInstance<IrDeclaration>() +
            types.flatMap(::classes)
    }

    private fun classes(t: IrType): List<IrClass> =
        listOfNotNull(t.classOrNull?.owner) +
            (t as? IrSimpleType)
                ?.arguments
                .orEmpty()
                .mapNotNull { it.typeOrNull }
                .flatMap(::classes)
}
