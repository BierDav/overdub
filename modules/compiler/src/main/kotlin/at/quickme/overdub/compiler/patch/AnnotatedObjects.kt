package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Callee
import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Unsupported
import org.jetbrains.kotlin.ir.declarations.IrFunction

/**
 * Finds the functions that make an object with annotations that the app can read while it runs, see
 * [GCls.annotated]. The object can also be in an inline function, a default value or a function
 * without an entry, which belong to the callers.
 *
 * @param has whether the installed app has this entry point
 */
internal class AnnotatedObjects(
    private val g: Gen,
    private val items: List<Item>,
    private val has: (String) -> Boolean,
) {
    private val users = HashMap<Any, MutableList<Any>>()
    private val found = ArrayList<Any>()
    private val byFunction by lazy { items.filter { it.fn != null }.associateBy { it.fn } }

    fun makers(): Set<Item> {
        if (!g.jvm || g.clr) return emptySet()
        val seen = HashSet<Any>()
        val open = ArrayDeque<Any>(items.mapNotNull { it.g })
        while (open.isNotEmpty()) {
            val x = open.removeLast()
            if (!seen.add(x)) continue
            if (x is GCls && x.annotated != null) found.add(x)
            for (y in uses(x)) {
                users.getOrPut(y) { ArrayList() }.add(x)
                open.addLast(y)
            }
        }
        val makers = HashSet<Any>()
        open.addAll(found)
        while (open.isNotEmpty()) {
            val x = open.removeLast()
            if (makers.add(x)) open.addAll(users[x].orEmpty())
        }
        return items.filterTo(HashSet()) { i -> i.g?.let { it in makers } == true }
    }

    private fun uses(x: Any): List<Any> =
        when (x) {
            is GCls ->
                x.ext?.let { listOfNotNull(behind(it.name)) }
                    ?: listOf(x.methods.values, x.bridge.values, x.ifaces, listOfNotNull(x.sup))
                        .flatten()
            is GStatic -> x.ext?.let { listOfNotNull(behind(it.name)) } ?: listOfNotNull(x.init)
            is GFn ->
                x.ext?.let { listOfNotNull(behind(it.name)) }
                    ?: x.fixes.toList().mapNotNull {
                        if (it.kind == 'F') called(it.v)
                        else it.v as? GFn ?: it.v as? GCls ?: it.v as? GStatic
                    }
            else -> emptyList()
        }

    /** What another module has for this name. */
    private fun behind(name: String, kind: String = ""): Any? {
        val all = g.others.parts
        val module = Keys.moduleOf(name) ?: return all.firstNotNullOfOrNull { it.find(kind + name) }
        return all.firstOrNull { it.exports.name == module }?.find?.invoke(kind + Keys.inside(name))
    }

    /** The code of a function that an update cannot call in the app. */
    private fun called(f: Any): Any? =
        when {
            f is Callee -> if (f.inline) f.code ?: behind(f.key, "fn:") else null
            f !is IrFunction -> null
            f.isInline ->
                try {
                    g.function(f).also { g.drain() }
                } catch (_: Unsupported) {
                    null
                }
            has("call:" + Keys.fn(f)) -> null
            else -> byFunction[f]?.g
        }
}
