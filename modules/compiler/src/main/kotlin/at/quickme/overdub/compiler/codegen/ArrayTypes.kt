package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.compiler.codegen.Gen.Companion.mostDerived
import at.quickme.overdub.op.Op
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/*
 * Which array an update makes for a class that only it has. The JVM has no `Line[]` for such a
 * class, but its objects are a `Shape` for the JVM as well if `Line` is one. So `arrayOf(Line(1))` is
 * a `Shape[]`, and the installed app can take it wherever it takes one.
 */

/**
 * An array as the JVM knows it, such as `Shape[][]`.
 *
 * @param element null if there can be anything in it
 */
internal data class ArrayShape(val depth: Int, val element: IrClass?) {
    /** Whether the JVM takes this array where it expects [other]. */
    fun fits(other: ArrayShape): Boolean =
        if (other.element == null) depth >= other.depth
        else depth == other.depth && element?.isSubclassOf(other.element) == true

    /** What to write for an array of the update that has to be this one. */
    fun instead(): String {
        val of = element?.takeIf { depth == 1 && it.typeParameters.isEmpty() }
        return "Use a list" + (of?.let { " or arrayOf<${it.name}>(…)" } ?: "")
    }

    override fun toString() = "Array<".repeat(depth) + (element?.name ?: "*") + ">".repeat(depth)
}

internal fun IrType.isAnyArray() = isArray() || isNullableArray()

/** Null if this is not an array of objects. */
internal fun IrType.arrayShape(): ArrayShape? {
    if (!isAnyArray()) return null
    val element = (this as IrSimpleType).arguments.single().typeOrNull?.erased()
    return element?.arrayShape()?.let { ArrayShape(it.depth + 1, it.element) }
        ?: ArrayShape(1, element?.classOrNull?.owner?.takeIf { !it.isAny() })
}

/** `Shape` for `T : Shape`. */
private fun IrType.erased(): IrType? {
    val p = classifierOrNull as? IrTypeParameterSymbol ?: return this
    return p.owner.superTypes.firstNotNullOfOrNull { b ->
        b.erased()?.takeIf { it.classOrNull?.owner?.isAny() != true }
    }
}

/** The array that an update makes for a [static] one, which has a class of the update in it. */
internal fun Gen.madeFor(static: ArrayShape): ArrayShape {
    val c = static.element ?: return static
    if (!jvm && !clr) return ArrayShape(1, null)
    if (static.depth == 1) return ArrayShape(1, if (isInterp(c)) elementFor(c) else c)
    val inner = madeFor(ArrayShape(static.depth - 1, c))
    return when {
        offersArrayOf(typeOf(inner)) -> ArrayShape(inner.depth + 1, inner.element)
        offersArrayOf(typeOf(ArrayShape(1, null))) -> ArrayShape(2, null)
        else -> ArrayShape(1, null)
    }
}

/** What to call for an array with these elements. */
private fun Gen.creatorOf(element: IrType): String {
    val exact = "arr:" + Keys.element(element)
    return if (have?.invoke(exact) != false) exact else "arr:" + Keys.ty(element)
}

private fun Gen.offersArrayOf(element: IrType): Boolean {
    // `arr:kotlin.Array` makes an `Object[][]`
    val key =
        if (element.arrayShape()?.element == null) creatorOf(element)
        else "arr:" + Keys.element(element)
    return have?.invoke(key) != false
}

private fun Gen.typeOf(shape: ArrayShape): IrType =
    builtIns.arrayClass.typeWith(
        when {
            shape.depth > 1 -> typeOf(shape.copy(depth = shape.depth - 1))
            shape.element != null -> shape.element.symbol.starProjectedType
            else -> builtIns.anyType
        }
    )

/** What the objects of [c] are for the JVM, and what it can make an array of. */
private fun Gen.elementFor(c: IrClass): IrClass? =
    arrayElements
        .getOrPut(c) {
            // only one without an interface can have none
            val can =
                mostDerived(nativeAbove(c)).filter {
                    jvm && offersArrayOf(it.symbol.starProjectedType)
                }
            val needed = arraysInCode.keys.mapNotNull { it.element }.filter { isWanted(c, it) }
            val best = can.filter { e -> needed.all { e.isSubclassOf(it) } }.ifEmpty { can }
            listOfNotNull(best.firstOrNull { isApp(it) || isOther(it) } ?: best.firstOrNull())
        }
        .singleOrNull()

/** Whether an array of [c] could be one of [other] in a native build. An entry is not an `Enum`. */
private fun Gen.isWanted(c: IrClass, other: IrClass): Boolean {
    if (isInterp(other) || !c.isSubclassOf(other)) return false
    val isEnum = c.kind == ClassKind.ENUM_CLASS || c.kind == ClassKind.ENUM_ENTRY
    return !isEnum || other.kotlinFqName.asString() !in ONLY_REAL_ENUMS + ORDERED
}

/** The first classes and interfaces above [c] that the installed app has. */
private fun Gen.nativeAbove(c: IrClass): List<IrClass> =
    c.superTypes
        .mapNotNull { it.classOrNull?.owner }
        .flatMap {
            when {
                it.isAny() || it.kotlinFqName.asString() == "kotlin.Enum" -> emptyList()
                isInterp(it) -> nativeAbove(it)
                else -> listOf(it)
            }
        }
        .distinct()

/** Makes an array of the type [type], which has a class of the update in it, in [d]. */
internal fun FnGen.newArrayOfUpdate(d: Int, n: Int, type: IrType) {
    // everywhere else there is only one kind of array for objects
    if (!g.jvm && !g.clr) return emit(Op.NAR, d, n, 0)
    val made = g.madeFor(type.arrayShape()!!)
    val element =
        if (made.depth > 1) g.typeOf(made.copy(depth = made.depth - 1))
        else made.element?.symbol?.starProjectedType
    val maker = element?.let {
        Native(g.creatorOf(it), it.classOrNull!!.owner.fileIfApp(), "arr", it)
    }
    newArrayBy(d, n, maker, "arr:" + Keys.element(type))
}

/** An array is only one thing, but code can need it as two: `Shape[]` and `Named[]`. */
internal fun FnGen.noOtherArray(static: ArrayShape) {
    if (!g.jvm && !g.clr) return
    val c = static.element ?: return
    val made = g.madeFor(static)
    val (other, place) =
        g.arraysInCode.entries.firstOrNull { (other, _) ->
            static.fits(other) &&
                !made.fits(other) &&
                (other.element == null || g.isWanted(c, other.element))
        } ?: return
    // in a function without a change, the native code makes the right one
    f.lacks =
        f.lacks
            ?: "${c.described()} exists only in the update or is replaced by it, so the installed " +
                "app cannot take an array of it as an $other, which $place has. " +
                other.instead()
}

/** `x as? Array<Mode>`: nothing in an array says that the update made it for `Mode`. */
internal fun FnGen.noArrayCheck(type: IrType, value: IrType) {
    if (!g.jvm && !g.clr) return
    val shape = type.arrayShape() ?: return
    val c = shape.element?.takeIf { g.isInterp(it) } ?: return
    if (subst(value).arrayShape()?.fits(shape) != true)
        no(
            "a check for an $shape cannot tell it from other arrays, because ${c.described()} " +
                "exists only in the update or is replaced by it. Use an Array<*> and check " +
                "its elements"
        )
}

/** Finds the types of all arrays in the code of a module, with the first place of each. */
internal class ArraysInCode(private val module: IrModuleFragment) : IrVisitorVoid() {
    private val found = LinkedHashMap<ArrayShape, String>()
    private val seen = HashSet<IrType>()
    private val arraysOf = ReifiedArrays()
    private lateinit var file: IrFile

    fun find(): Map<ArrayShape, String> {
        module.acceptVoid(this)
        return found
    }

    private fun add(t: IrType?, at: IrElement) {
        if (t !is IrSimpleType || !seen.add(t)) return
        t.arrayShape()?.let { add(it, at) }
        for (a in t.arguments) add(a.typeOrNull, at)
    }

    private fun add(shape: ArrayShape, at: IrElement) {
        found.getOrPut(shape) {
            val entry = file.fileEntry
            val line = entry.getLineNumber(maxOf(at.startOffset, 0)) + 1
            entry.name.substringAfterLast('/') + ":" + line
        }
    }

    override fun visitFile(declaration: IrFile) {
        file = declaration
        super.visitFile(declaration)
    }

    override fun visitElement(element: IrElement) {
        when (element) {
            is IrExpression -> expression(element)
            is IrValueDeclaration -> add(element.type, element)
            is IrField -> add(element.type, element)
            is IrFunction -> add(element.returnType, element)
            is IrClass -> for (t in element.superTypes) add(t, element)
        }
        element.acceptChildrenVoid(this)
    }

    private fun expression(e: IrExpression) {
        add(e.type, e)
        when (e) {
            is IrTypeOperatorCall -> add(e.typeOperand, e)
            is IrClassReference -> add(e.classType, e)
            is IrFunctionAccessExpression -> {
                val fn = e.symbol.owner
                for ((i, t) in e.typeArguments.withIndex()) {
                    add(t, e)
                    // `x as Array<T>` and `all.isArrayOf<Shape>()`
                    val p = fn.typeParameters.getOrNull(i)?.takeIf { it.isReified }
                    val c = (t?.classifierOrNull as? IrClassSymbol)?.owner
                    if (p != null && c != null && !c.isAny() && arraysOf.canBe(e, p))
                        add(
                            t.arrayShape()?.let { it.copy(depth = it.depth + 1) }
                                ?: ArrayShape(1, c),
                            e,
                        )
                }
                if (!fn.isOfKotlin()) for (p in fn.parameters) add(p.type, e)
            }
        }
    }
}

/** Which functions look at an array of their `reified T`. `x is T` alone is none. */
private class ReifiedArrays {
    private val known = HashMap<Pair<IrElement, IrTypeParameter>, Boolean>()

    /**
     * Whether the function that [call] calls does so with its type parameter [p]. Also true if its
     * code is not there, as for one of a library.
     */
    fun canBe(call: IrFunctionAccessExpression, p: IrTypeParameter): Boolean {
        val fn = call.symbol.owner
        val body = fn.body ?: return true
        val defaults =
            fn.parameters
                .filter { call.arguments[it.indexInParameters] == null }
                .mapNotNull { it.defaultValue }
        return (defaults + body).any { code -> known.getOrPut(code to p) { isIn(code, p) } }
    }

    private fun isIn(code: IrElement, p: IrTypeParameter): Boolean {
        var found = false
        // an array in a `List<Array<T>>` counts where it comes out
        fun look(t: IrType?) {
            if (t !is IrSimpleType || !t.isAnyArray()) return
            val element = t.arguments.single().typeOrNull
            if (element?.classifierOrNull == p.symbol) found = true else look(element)
        }
        code.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    when (element) {
                        is IrExpression -> look(element)
                        is IrValueDeclaration -> look(element.type)
                        is IrFunction -> look(element.returnType)
                        is IrClass -> element.superTypes.forEach(::look)
                    }
                    if (!found) element.acceptChildrenVoid(this)
                }

                private fun look(e: IrExpression) {
                    look(e.type)
                    if (e is IrTypeOperatorCall) look(e.typeOperand)
                    if (e is IrClassReference) look(e.classType)
                    if (e !is IrFunctionAccessExpression) return
                    val own = e.symbol.owner.typeParameters
                    for ((i, t) in e.typeArguments.withIndex()) {
                        val to = own.getOrNull(i)?.takeIf { it.isReified } ?: continue
                        look(t)
                        if (t?.classifierOrNull == p.symbol && canBe(e, to)) found = true
                    }
                }
            }
        )
        return found
    }
}
