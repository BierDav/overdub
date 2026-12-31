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

    /** @param isApp whether an update can change a declaration, in this or another module */
    class Finder(private val isApp: (IrDeclaration) -> Boolean) {
        /** All constructors for which that is worth it. */
        fun of(items: List<Item>): List<StartArguments> =
            items
                .filter { it.id >= 0 && it.kind != "fn" }
                .groupBy { it.owner.parent as? IrClass }
                .mapNotNull { (c, all) -> c?.let { of(it, all) } }

        /** About how many bytes the arrays for [all] start values of a class take. */
        fun size(all: List<Item>): Int {
            val array = all.maxOf { it.params.size } * ARGUMENT
            val shared = (all.first().owner.parent as? IrClass)?.let { of(it, all) }
            return if (shared == null) all.size * array
            else
                (all.size - shared.parts.size) * array +
                    shared.size(array) +
                    shared.parts.size * SHARED +
                    codeSize(shared.start.delegation()!!)
        }

        private fun StartArguments.size(array: Int) = (1 + renewed.size) * (array + LOOK)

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
            val array = start.parameters.size * ARGUMENT
            return StartArguments(start, parts, renewed(c, parts.associateBy { it.owner })).takeIf {
                it.size(array) < parts.size * array
            }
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
                mayHaveUpdate = mayHaveUpdate || code.canStartUpdate(isApp)
            }
            return r
        }
    }

    private companion object {
        /** About how many bytes it takes to look for an update once more. */
        const val LOOK = 100

        /** What a check with the shared array takes more than one with its own. */
        const val SHARED = 20
    }
}

/**
 * Whether this could run code of the app. Libraries do that as well: `setOf(user)` calls its
 * `hashCode`, and `"$user"` its `toString`. So this only trusts what is known.
 */
private fun IrElement.canStartUpdate(isApp: (IrDeclaration) -> Boolean): Boolean {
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
                val f = expression.symbol.owner
                val isHarmless =
                    f.isOnlyField() || !isApp(f) && f.isOfLibrary() && isHarmless(expression)
                if (isHarmless) super.visitFunctionAccess(expression) else found = true
            }

            // the first use of an object, an enum or a file runs its start values
            private fun use(d: IrDeclarationWithName) {
                if (isApp(d) || !d.isOfLibrary()) found = true
            }

            override fun visitGetObjectValue(expression: IrGetObjectValue) =
                use(expression.symbol.owner)

            override fun visitGetEnumValue(expression: IrGetEnumValue) =
                use(expression.symbol.owner)

            override fun visitGetField(expression: IrGetField) {
                val field = expression.symbol.owner
                if (field.isStatic) use(field)
                super.visitGetField(expression)
            }

            override fun visitSetField(expression: IrSetField) {
                val field = expression.symbol.owner
                if (field.isStatic) use(field)
                super.visitSetField(expression)
            }

            override fun visitStringConcatenation(expression: IrStringConcatenation) {
                if (expression.arguments.all { it.type.isPlain() })
                    super.visitStringConcatenation(expression)
                else found = true
            }
        }
    )
    return found
}

/** @param call of a library function */
private fun isHarmless(call: IrFunctionAccessExpression): Boolean {
    val f = call.symbol.owner
    val name = f.kotlinFqName.asString()
    // `enumValueOf<Kind>("A")` is the first use of `Kind`
    val usesType =
        f.typeParameters.any {
            it.isReified && call.typeArguments[it.index]?.isPlain() != true
        }
    return name in STORES ||
        name !in BY_NAME && !usesType && call.arguments.all { it == null || it.type.isPlain() }
}

/**
 * Such as `val name = "…"` in a class: no code of its own, and none in a subclass either. Outside
 * of a class, the first use runs the start values of the file.
 */
private fun IrFunction.isOnlyField() =
    this is IrSimpleFunction &&
        isDefaultAccessor() &&
        dispatchReceiverParameter != null &&
        (modality == Modality.FINAL || parentClassOrNull?.modality == Modality.FINAL)

/** Nobody can give an object of this type code of their own. */
private fun IrType.isPlain(): Boolean {
    val type = makeNotNull()
    return type.isPrimitiveType() ||
        type.isUnsignedType() ||
        type.isString() ||
        type.isNothing() ||
        type.isUnit() ||
        type.isPrimitiveArray()
}

private fun IrDeclarationWithName.isOfLibrary() =
    fqNameWhenAvailable?.asString().orEmpty().let { name -> LIBRARIES.any(name::startsWith) }

private val LIBRARIES =
    listOf("kotlin.", "kotlinx.", "java.", "androidx.", "org.jetbrains.compose.")

/** They run code that only its name says. */
private val BY_NAME =
    setOf(
        "java.lang.Class.forName",
        "java.lang.System.load",
        "java.lang.System.loadLibrary",
        "java.util.ResourceBundle.getBundle",
    )

/** They only keep what they get. */
private val STORES =
    setOf(
        "androidx.compose.runtime.mutableStateOf",
        "kotlin.Pair.<init>",
        "kotlin.arrayOf",
        "kotlin.collections.arrayListOf",
        "kotlin.collections.listOf",
        "kotlin.collections.listOfNotNull",
        "kotlin.collections.mutableListOf",
        "kotlin.lazy",
        "kotlin.lazyOf",
        "kotlin.to",
        "kotlinx.coroutines.flow.MutableStateFlow",
    )
