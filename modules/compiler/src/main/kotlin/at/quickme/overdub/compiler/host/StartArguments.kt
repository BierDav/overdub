@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.delegation
import at.quickme.overdub.compiler.codegen.isDefaultAccessor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * A constructor runs the start values and init blocks of its class, and an update can replace each
 * of them. The new code may use every parameter of the constructor, so it gets all of them in an
 * array. If each start value made one of its own, a constructor would grow with the square of its
 * fields. So the constructor makes one for all, in a local variable, and only if the update has
 * something for this class. A constructor that would not get smaller stays as it is: one with few
 * parameters, or with code of the app in most start values.
 *
 * @param start the primary constructor
 * @param parts what an update can replace here, in order
 * @param renewed those that look again whether there is an update. Code before them could have
 *   started one: `init { Updates.start(…) }`.
 */
internal class StartArguments(
    val start: IrConstructor,
    val parts: List<Item>,
    val renewed: Set<Item>,
) {
    val first
        get() = parts.minOf { it.id }

    val last
        get() = parts.maxOf { it.id }

    /** Set as soon as the constructor has it. */
    lateinit var variable: IrVariable

    companion object {
        /** About how many bytes it takes to look for an update once more. */
        private const val LOOK = 100

        /** All constructors for which that is worth it. */
        fun of(items: List<Item>): List<StartArguments> =
            items
                .filter { it.id >= 0 && it.kind != "fn" }
                .groupBy { it.owner.parent as? IrClass }
                .mapNotNull { (c, all) -> c?.let { of(it, all) } }

        /** How many arrays the constructor makes for [all] start values of a class. */
        fun arrays(all: List<Item>): Int {
            val shared = (all.first().owner.parent as? IrClass)?.let { of(it, all) }
            return if (shared == null) all.size
            else all.size - shared.parts.size + 1 + shared.renewed.size
        }

        private fun of(c: IrClass, all: List<Item>): StartArguments? {
            // Kotlin/JVM takes only the init blocks out of the constructor of a value class. It has
            // one field, so there is nothing to share.
            if (c.isValue) return null
            val start = c.primaryConstructor ?: return null
            val parts = all.filter {
                if (it.kind == "ctor") it.owner === start
                else it.params.size == start.parameters.size + 1
            }
            if (start.parameters.isEmpty() || parts.size < 2 || start.delegation() == null)
                return null
            val renewed = renewed(c, parts.associateBy { it.owner })
            val array = start.parameters.size * ARGUMENT
            if ((1 + renewed.size) * (array + LOOK) >= parts.size * array) return null
            return StartArguments(start, parts, renewed)
        }

        private fun renewed(c: IrClass, parts: Map<IrDeclaration, Item>): Set<Item> {
            val r = HashSet<Item>()
            var mayHaveUpdate = false
            for (d in c.declarations) {
                val owner = if (d is IrProperty) d.backingField ?: continue else d
                val code =
                    when (owner) {
                        is IrField -> owner.initializer
                        is IrAnonymousInitializer -> owner.body
                        else -> null
                    } ?: continue
                val part = parts[owner]
                if (mayHaveUpdate && part != null) {
                    r.add(part)
                    mayHaveUpdate = false
                }
                mayHaveUpdate = mayHaveUpdate || code.canStartUpdate()
            }
            return r
        }
    }
}

/** Whether this runs code of the app or of a library that is not known for sure to run none. */
private fun IrElement.canStartUpdate(): Boolean {
    var found = false
    acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }

            // it does not run here, and what runs it is a call
            override fun visitFunction(declaration: IrFunction) = Unit

            override fun visitClass(declaration: IrClass) = Unit

            override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                if (isHarmless(expression)) super.visitFunctionAccess(expression) else found = true
            }

            override fun visitGetObjectValue(expression: IrGetObjectValue) {
                val name = expression.symbol.owner.kotlinFqName.asString()
                if (HARMLESS.none { name.startsWith(it) }) found = true
            }
        }
    )
    return found
}

private fun isHarmless(call: IrFunctionAccessExpression): Boolean {
    val f = call.symbol.owner
    val name = f.kotlinFqName.asString()
    if (name == "kotlin.lazy" || f.isOnlyField()) return true
    if (call.arguments.any { it is IrFunctionExpression || it.isFunction() }) return false
    // The app could have made the object that a member belongs to: a `Runnable`, a `Lazy`.
    val type = f.dispatchReceiverParameter?.type
    return if (type == null) HARMLESS.any(name::startsWith)
    else type.isPrimitiveType() || type.isString() || name.startsWith("kotlin.collections.")
}

/**
 * Such as `val name = "…"` in a class: no code of its own, and none in a subclass either. Outside of
 * a class, the first use runs the start values of the file.
 */
private fun IrFunction.isOnlyField() =
    this is IrSimpleFunction &&
        isDefaultAccessor() &&
        dispatchReceiverParameter != null &&
        (modality == Modality.FINAL || parentClassOrNull?.modality == Modality.FINAL)

private fun IrExpression?.isFunction() =
    this?.type?.classFqName?.asString().orEmpty().let {
        it.startsWith("kotlin.Function") ||
            it.startsWith("kotlin.reflect.") ||
            it.startsWith("kotlin.coroutines.SuspendFunction")
    }

/** Libraries that only call what they get. */
private val HARMLESS = listOf("kotlin.", "kotlinx.", "java.", "androidx.", "org.jetbrains.")
