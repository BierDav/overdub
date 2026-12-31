@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.delegation
import at.quickme.overdub.compiler.codegen.isSusp
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Writes the entry checks into the app: each function and each start value first looks whether an
 * update has a new version of it.
 *
 * @param part the host object if this is not the module that starts the app
 */
internal class EntryChecks(
    private val ctx: IrPluginContext,
    th: Thunks,
    private val g: Gen,
    private val part: IrClass?,
) {
    private val on =
        ctx.referenceProperties(
                CallableId(FqName("at.quickme.overdub"), Name.identifier("overdubOn"))
            )
            .single()
            .owner
            .getter!!
    private val suffix = if (part == null) "" else "In"
    private val check = th.rt("overdubCheck$suffix")
    private val checkAny = th.rt("overdubCheckAny$suffix")
    private val call = th.rt("overdubCall$suffix")
    private val callSuspend = th.rt("overdubCall${suffix}S")
    private val array = ctx.irBuiltIns.arrayClass.typeWith(ctx.irBuiltIns.anyNType)
    private val unit = ctx.irBuiltIns.unitType

    /** @param shared the arguments that [i] has in common with the rest of its constructor */
    fun add(i: Item, shared: StartArguments?) {
        if (shared != null && i === shared.parts.first()) declare(shared)
        when (i.kind) {
            "fn" -> addToFunction(i, i.fn!!)
            "ctor" -> addToConstructor(i, i.owner as IrConstructor, shared)
            "init" -> addToField(i, i.owner as IrField, shared)
            else -> addToBlock(i, i.owner as IrAnonymousInitializer, shared)
        }
    }

    /** A call of [f] with the number [id] of a function in front of [arguments]. */
    private fun IrBuilderWithScope.ask(
        f: IrSimpleFunctionSymbol,
        id: Int,
        vararg arguments: IrExpression,
    ) =
        irCall(f).also { c ->
            val all = listOfNotNull(part?.let { irGetObject(it.symbol) }, irInt(id)) + arguments
            all.forEachIndexed { n, a -> c.arguments[n] = a }
        }

    /** `overdubOn && c`: without an update this is one load and one branch. */
    private fun IrBuilderWithScope.guard(c: IrExpression, first: IrExpression = irCall(on)) =
        irIfThenElse(ctx.irBuiltIns.booleanType, first, c, irFalse())

    private fun addToFunction(i: Item, f: IrFunction) {
        // Kotlin/JVM takes for granted that a delegated member only passes the call on, and leaves
        // out the code for a suspension. With the check it does more than that.
        if (f.isSusp && f.origin == IrDeclarationOrigin.DELEGATED_MEMBER)
            f.origin = IrDeclarationOrigin.DEFINED
        val bl = DeclarationIrBuilder(ctx, f.symbol, f.startOffset, f.startOffset)
        val b = f.body!!
        val stm =
            with(bl) {
                val c =
                    ask(
                        if (f.isSusp) callSuspend else call,
                        i.id,
                        irVararg(ctx.irBuiltIns.anyNType, f.parameters.map { irGet(it) }),
                    )
                irIfThen(
                    unit,
                    guard(ask(check, i.id)),
                    if (f.returnType.isUnit())
                        irBlock {
                            +c
                            +irReturn(irUnit())
                        }
                    else if (f.returnType.isNothing()) irBlock { +c }
                    else irReturn(castTo(c, f.returnType)),
                )
            }
        if (b is IrBlockBody) b.statements.add(0, stm)
        else if (b is IrExpressionBody)
            f.body = bl.irBlockBody {
                +stm
                +irReturn(b.expression)
            }
    }

    // ---- constructors
    private fun IrBuilderWithScope.argumentsOf(i: Item): IrExpression {
        val self = i.owner.parentClassOrNull?.takeIf { g.loadsItself(it) }?.thisReceiver
        val all = i.params.map { if (it === self) irNull() else irGet(it) }
        return irVararg(ctx.irBuiltIns.anyNType, all)
    }

    /** All arguments if the update has something for this constructor, otherwise null. */
    private fun IrBuilderWithScope.argumentsIfNeeded(a: StartArguments) =
        irIfThenElse(
            array.makeNullable(),
            guard(ask(checkAny, a.first, irInt(a.last))),
            argumentsOf(a.parts.first { it.kind != "ctor" }),
            irNull(),
        )

    private fun declare(a: StartArguments) =
        with(DeclarationIrBuilder(ctx, a.start.symbol)) {
            a.variable =
                scope.createTemporaryVariable(
                    argumentsIfNeeded(a),
                    "overdubArguments",
                    isMutable = a.renewed.isNotEmpty(),
                    irType = array.makeNullable(),
                )
            a.variable.parent = a.start
            val all = (a.start.body as IrBlockBody).statements
            all.add(all.indexOf(a.start.delegation()!!) + 1, a.variable)
        }

    /** Code before [i] could have started an update. */
    private fun IrBuilderWithScope.renew(i: Item, a: StartArguments?): IrStatement? {
        if (a == null || i !in a.renewed) return null
        return irIfThen(
            unit,
            irEqualsNull(irGet(a.variable)),
            irSet(a.variable, argumentsIfNeeded(a)),
        )
    }

    /** The call of the new version of [i], and the condition for it. */
    private fun <T> replacing(
        i: Item,
        a: StartArguments?,
        at: IrSymbol,
        use: DeclarationIrBuilder.(IrExpression, IrExpression) -> T,
    ): T =
        with(DeclarationIrBuilder(ctx, at)) {
            if (a == null) use(ask(call, i.id, argumentsOf(i)), guard(ask(check, i.id)))
            else
                use(
                    ask(call, i.id, irImplicitCast(irGet(a.variable), array)),
                    guard(ask(check, i.id), irNotEquals(irGet(a.variable), irNull())),
                )
        }

    private fun addToConstructor(i: Item, c: IrConstructor, a: StartArguments?) =
        replacing(i, a, c.symbol) { new, isNew ->
            // the rest has to stay at the top level, inner classes are recognized by it
            val all = (c.body as IrBlockBody).statements
            all.add(
                all.indexOf(a?.variable ?: c.delegation()!!) + 1,
                irIfThen(
                    unit,
                    isNew,
                    irBlock {
                        +new
                        +irReturn(irUnit())
                    },
                ),
            )
        }

    private fun addToField(i: Item, f: IrField, a: StartArguments?) =
        replacing(i, a, f.symbol) { new, isNew ->
            val old = f.initializer!!.expression
            val value = irIfThenElse(f.type, isNew, castTo(new, f.type), old)
            val renewed =
                renew(i, a)?.let {
                    irBlock(resultType = f.type) {
                        +it
                        +value
                    }
                }
            f.initializer = irExprBody(renewed ?: value)
        }

    private fun addToBlock(i: Item, block: IrAnonymousInitializer, a: StartArguments?) =
        replacing(i, a, block.symbol) { new, isNew ->
            val all = block.body.statements
            val olds = all.toList()
            all.clear()
            renew(i, a)?.let(all::add)
            all.add(
                irIfThenElse(
                    unit,
                    isNew,
                    irBlock(resultType = unit) {
                        +new
                        +irUnit()
                    },
                    irBlock(resultType = unit) { olds.forEach { +it } },
                )
            )
        }
}
