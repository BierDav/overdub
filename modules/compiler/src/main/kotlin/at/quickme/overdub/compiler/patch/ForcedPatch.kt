@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.codegen.Callee
import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Unsupported
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.host.Thunks
import at.quickme.overdub.compiler.parts.Entry
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.PartFile
import java.io.File
import org.jetbrains.kotlin.backend.common.extensions.*
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.compiler.plugin.*
import org.jetbrains.kotlin.config.*
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.builders.declarations.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.expressions.impl.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.*

internal fun OverdubExtension.force(
    g: Gen,
    its: List<Item>,
    th: Thunks,
    part: Part,
    names: Map<String, Any>,
) {
    val prob = linkProblems(g, its, th)
    // callers and fields that stay native expect the native anonymous object
    for (i in its) if (anon(i.fn?.returnType ?: (i.owner as? IrField)?.type ?: continue))
        i.bad = i.bad ?: "is an anonymous object without a declared type"
    val good = its.filter {
        it.id >= 0 && it.g != null && it.bad == null && prob[it.g!!] == null
    }
    val set = good.mapNotNull { it.fn }.toSet()
    part.isPatched = { _, f -> f in set }
    good.mapTo(part.entries) { Entry(it.id, it.g!!, "") }
    val info =
        "good=${good.size} of=${th.nFns}\n" +
            its.filter { it.id >= 0 && it !in good }
                .joinToString("\n") {
                    "NOT ${it.key}: ${it.bad ?: it.g?.let { g -> prob[g] }}"
                } +
            "\n"
    val out = File(o["out"]!!)
    if (g.others.name != "") {
        val patched = set.mapTo(HashSet()) { Keys.fn(it) }
        PartFile.write(out, part, names, patched, emptySet(), g::codeOf)
        return File(out.path + ".info").writeText(info)
    }
    val places = part.installed.uses.keys.toList()
    val modules = g.others.parts.filter { it.exports.name in places }
    for (p in modules) p.number = places.indexOf(p.exports.name) + 1
    val l = Link(g, part, modules)
    val bytes = l.write(o["label"] ?: "force")
    if (l.errors.isNotEmpty()) warn("force link: " + l.errors.take(5))
    out.writeBytes(bytes)
    File(out.path + ".info").writeText(info + l.dump())
}

/** Translation can succeed even when a native call was left out of the app, e.g. compileOnly. */
internal fun linkProblems(g: Gen, its: List<Item>, th: Thunks): Map<Any, String?> {
    val offered = g.others.parts.flatMapTo(HashSet()) { it.offered }
    return linkProblems(g, its, { it in th.ids || it in offered }, { th.failed[it] })
}

/**
 * @param has whether the installed app has this entry point
 * @param roots the only ones to look at, with all that they use
 */
internal fun linkProblems(
    g: Gen,
    its: List<Item>,
    has: (String) -> Boolean,
    failed: (String) -> String? = { null },
    roots: List<Item> = its,
): Map<Any, String?> {
    val prob = HashMap<Any, String?>()
    fun p(f: GFn): String? {
        if (f in prob) return prob[f]
        prob[f] = null
        (f.bad ?: f.lacks)?.let {
            prob[f] = it
            return it
        }
        f.ext?.let {
            return g.others.content(it.name)?.bad
        }
        if (f.n == 0) return "empty ${f.name}".also { prob[f] = it }
        fun pc(c: GCls): String? {
            if (c in prob) return prob[c]
            prob[c] = null
            for (x in c.methods.values + c.bridge.values) p(x)?.let {
                prob[c] = it
                return it
            }
            c.sup?.let { s ->
                pc(s)?.let {
                    prob[c] = it
                    return it
                }
            }
            return null
        }
        for (x in f.fixes) {
            val r =
                when (x.kind) {
                    'N' -> if (has(x.v as String)) null else "thunk failed: ${x.v} ${failed(x.v)}"
                    'I' -> p(x.v as GFn)
                    'C' -> pc(x.v as GCls)
                    'V' -> (x.v as GStatic).init?.let { p(it) }
                    'F' -> callProblem(x.v, g, has, failed, its, ::p)
                    else -> null
                }
            if (r != null) {
                prob[f] = r
                return r
            }
        }
        return null
    }
    repeat(3) {
        val old = prob.filterValues { it != null }
        prob.clear()
        prob.putAll(old)
        for (i in roots) i.g?.let { p(it) }
    }
    return prob
}

private fun callProblem(
    target: Any,
    g: Gen,
    has: (String) -> Boolean,
    failed: (String) -> String?,
    items: List<Item>,
    check: (GFn) -> String?,
): String? {
    if (target is Callee)
        return if (target.inline) g.others.content("fn:" + target.key)?.bad else null
    if (target !is IrFunction) return null
    if (target.isInline)
        return try {
            val code = g.function(target)
            g.drain()
            check(code)
        } catch (e: Unsupported) {
            e.message
        }
    val key = Keys.fn(target)
    if (has("call:$key")) return null
    val item =
        items.firstOrNull { it.fn === target }
            ?: return "no thunk $key ${failed("call:$key").orEmpty()}"
    return item.bad ?: item.g?.let(check)
}

internal fun anon(t: IrType): Boolean =
    t is IrSimpleType &&
        ((t.classifier as? IrClassSymbol)?.owner?.isInsideCode() == true ||
            t.arguments.any { (it as? IrTypeProjection)?.let { p -> anon(p.type) } == true })
