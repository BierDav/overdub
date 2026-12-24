@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Unsupported
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.host.Thunks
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
    all: List<Item>,
    th: Thunks,
    hostId: String,
    n: Int,
) {
    val prob = HashMap<Any, String?>()
    fun p(f: GFn): String? {
        if (f in prob) return prob[f]
        prob[f] = null
        f.bad?.let {
            prob[f] = it
            return it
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
                    'N' -> if (x.v !in th.ids) "thunk failed: ${x.v} ${th.failed[x.v]}" else null
                    'I' -> p(x.v as GFn)
                    'C' -> pc(x.v as GCls)
                    'V' -> p((x.v as GStatic).init!!)
                    'F' -> {
                        val t = x.v as IrFunction
                        if (t.isInline) {
                            try {
                                val q = g.function(t)
                                g.drain()
                                p(q)
                            } catch (e: Unsupported) {
                                e.message
                            }
                        } else if ("call:" + Keys.fn(t) in th.ids) null
                        else {
                            val it2 = its.firstOrNull { it.fn === t }
                            if (it2 == null)
                                "no thunk ${Keys.fn(t)} ${th.failed["call:" + Keys.fn(t)] ?: ""}"
                            else it2.bad ?: it2.g?.let { q -> p(q) }
                        }
                    }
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
        for (i in its) i.g?.let { p(it) }
    }
    // callers and fields that stay native expect the native anonymous object
    for (i in its) if (anon(i.fn?.returnType ?: (i.owner as? IrField)?.type ?: continue))
        i.bad = i.bad ?: "is an anonymous object without a declared type"
    val good = its.filter {
        it.id >= 0 && it.g != null && it.bad == null && prob[it.g!!] == null
    }
    val set = good.mapNotNull { it.fn }.toSet()
    val l = Link(g, { th.ids[it] }, th.bmIds, { it in set })
    l.known = { "call:" + Keys.fn(it) in th.ids }
    val bytes = l.write(hostId, o["label"] ?: "force", good.map { it.id to it.g!! })
    if (l.errors.isNotEmpty()) warn("force link: " + l.errors.take(5))
    File(o["out"]!!).writeBytes(bytes)
    File(o["out"]!! + ".info")
        .writeText(
            "good=${good.size} of=$n\n" +
                its.filter { it.id >= 0 && it !in good }
                    .joinToString("\n") {
                        "NOT ${it.key}: ${it.bad ?: it.g?.let { g -> prob[g] }}"
                    } +
                "\n" +
                l.dump()
        )
}

internal fun anon(t: IrType): Boolean =
    t is IrSimpleType &&
        ((t.classifier as? IrClassSymbol)?.owner?.isInsideCode() == true ||
            t.arguments.any { (it as? IrTypeProjection)?.let { p -> anon(p.type) } == true })
