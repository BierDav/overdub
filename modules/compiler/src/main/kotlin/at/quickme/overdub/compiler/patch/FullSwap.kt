@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.SavedState
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.loc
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

/**
 * Full swap: the whole module except the host glue exists only in the patch, with file initializers
 * that run in source order.
 */
internal class FullSwap(
    private val ext: OverdubExtension,
    val m: IrModuleFragment,
    classes: List<IrClass>,
    host: IrClass,
    templates: Map<String, IrSimpleFunction>,
    rt: (String) -> IrSimpleFunction,
    jvm: Boolean,
    ctx: IrPluginContext,
    have: ((String) -> Boolean)?,
    savesEntries: Boolean = false,
) {
    val own =
        classes
            .filter {
                !it.isInsideCode() &&
                    it !== host &&
                    !ext.skipFile(it.file) &&
                    !ext.kept(it) &&
                    it.kind != ClassKind.ANNOTATION_CLASS
            }
            .toSet()
    val np =
        m.files
            .filter { !ext.skipFile(it) }
            .flatMap { it.declarations.filterIsInstance<IrProperty>() }
            .filter { it.backingField != null && !it.isConst && !ext.kept(it) }
            .toSet()
    val g =
        Gen(jvm, m, own, np, templates, rt, ctx.irBuiltIns, ext.others.asReplaced(), ext.clr)
            .also { x ->
                x.refs = ext.refs(ctx)
                x.serializable = ext.serializable(ctx)
                x.have = have
                if (have != null && ext.isAndroid(ctx))
                    x.savedState = SavedState(x, savesEntries, isHotReload = false)
                x.moved = { d -> !ext.kept(d) }
                x.wholeFile = { f ->
                    f.declarations
                        .filterIsInstance<IrProperty>()
                        .filter { it in np }
                        .takeIf { it.isNotEmpty() }
                }
            }
    val its: List<Item> =
        ext.items(m, host, g).also {
            for (i in it) if (
                !ext.kept(i.owner) &&
                    !(i.kind == "init" &&
                        (i.owner as IrField).correspondingPropertySymbol?.owner in np)
            )
                ext.build(g, i)
        }

    init {
        own.forEach(g::translate)
    }

    val errs = ArrayList<String>()

    /**
     * Native function id to its replacement. Methods of objects ignore the native object and use
     * the one of the patch.
     */
    fun entries(ids: Map<String, Int>): List<Pair<Int, GFn>> {
        val r = ArrayList<Pair<Int, GFn>>()
        for (i in its) if (
            i.kind == "fn" && !ext.kept(i.owner) && i.fn?.isInline != true && "'" !in i.key
        ) {
            val id = ids[i.key]?.takeIf { it >= 0 } ?: continue
            val x = i.g
            if (x == null) errs.add("${i.loc}: ${i.key}: ${i.bad}") else r.add(id to x)
        }
        for (c in own) if (c.kind == ClassKind.OBJECT)
            for (f in
                c.declarations.flatMap { d ->
                    when (d) {
                        is IrSimpleFunction -> listOf(d)
                        is IrProperty -> listOfNotNull(d.getter, d.setter)
                        else -> emptyList()
                    }
                }) {
                if (f.isFakeOverride || f.body == null) continue
                val k = Keys.cls(c)
                val key = Keys.fn(f).replace("$k.", k.removeSuffix("'") + ".")
                if ("'" in key) continue
                val id = ids[key]?.takeIf { it >= 0 } ?: continue
                r.add(id to g.forwarder(c, f))
            }
        // the glue may still create the native object: its init blocks belong to the old
        // version and must not run
        val names =
            own.filter { it.kind == ClassKind.OBJECT }
                .map { Keys.cls(it).removeSuffix("'") }
                .toSet()
        for ((k, id) in ids) if (
            k.startsWith("init#") && k.removePrefix("init#").substringBeforeLast('.') in names
        )
            if (id < 0)
                errs.add(
                    "${k.removePrefix("init#").substringBeforeLast('.')}: the installed app has no entry for its init block, which would run as well"
                )
            else
                r.add(
                    id to
                        GFn("nothing", listOf(0), 0, false).also {
                            it.nregs = 1
                            it.add(at.quickme.overdub.op.Op.RTU)
                            it.code = it.code.copyOf(it.n)
                        }
                )
        g.drain()
        return r
    }
}
