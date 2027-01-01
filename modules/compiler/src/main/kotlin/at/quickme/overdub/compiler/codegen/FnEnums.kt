package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.compiler.parts.Look
import at.quickme.overdub.compiler.parts.superNames
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.types.Variance

/*
 * The entries of an enum in an update are objects of the interpreter, not of `java.lang.Enum`. They
 * cannot go where native code takes only those, as in `EnumMap` or `putSerializable`.
 */

/** The class if the values of this type are entries that the interpreter has made. */
internal fun IrType?.enumOfUpdate(g: Gen): IrClass? =
    this?.classOrNull?.owner?.takeIf {
        (it.kind == ClassKind.ENUM_CLASS || it.kind == ClassKind.ENUM_ENTRY) && g.isInterp(it)
    }

private fun IrType?.isOnly(names: Set<String>): Boolean {
    val c = (this as? IrSimpleType)?.classifier ?: return false
    return if (c is IrTypeParameterSymbol) c.owner.superTypes.any { it.isOnly(names) }
    else (c.owner as? IrClass)?.kotlinFqName?.asString() in names
}

/** @return the enum whose entries get from a value of the type [from] to where [to] is expected */
internal fun Gen.lostEnum(from: IrType, to: IrType): IrClass? {
    from.enumOfUpdate(this)?.let {
        return if (to.isOnly(ONLY_REAL_ENUMS) || to.isOnly(ORDERED) && !isOrdered(it)) it else null
    }
    val expected = (to as? IrSimpleType)?.arguments ?: return null
    val given = (from as? IrSimpleType)?.seenAs(to)?.arguments ?: return null
    if (given.size != expected.size) return null
    val parameters = to.classOrNull?.owner?.typeParameters.orEmpty()
    return given.indices.firstNotNullOfOrNull { i ->
        val a = given[i].typeOrNull ?: return@firstNotNullOfOrNull null
        val b = expected[i].typeOrNull ?: return@firstNotNullOfOrNull null
        // `(Enum<*>) -> String` for `(Mode) -> String`: the entries go the other way
        val isInput =
            parameters.getOrNull(i)?.variance == Variance.IN_VARIANCE ||
                (expected[i] as? IrTypeProjection)?.variance == Variance.IN_VARIANCE ||
                i < given.lastIndex && to.isFunctionOrKFunction()
        if (isInput) lostEnum(b, a) else lostEnum(a, b)
    }
}

/** `ArrayList<Mode>` where a `List` is expected is a `List<Mode>`. */
private fun IrSimpleType.seenAs(other: IrSimpleType): IrSimpleType? {
    val c = other.classOrNull?.owner ?: return null
    return asSuper(c)
        ?: takeIf { (isFunctionOrKFunction() || isKProperty()) && other.isFunctionOrKFunction() }
}

private fun IrSimpleType.asSuper(c: IrClass): IrSimpleType? {
    val own = classOrNull?.owner ?: return null
    if (own.symbol == c.symbol) return this
    val given =
        own.typeParameters
            .zip(arguments) { p, a -> a.typeOrNull?.let { p.symbol to it } }
            .filterNotNull()
            .toMap()
    return own.superTypes.firstNotNullOfOrNull {
        (it.substitute(given) as? IrSimpleType)?.asSuper(c)
    }
}

/**
 * Whether native code can compare the entries. A new enum with an interface may only have a class
 * without that.
 */
internal fun Gen.isOrdered(c: IrClass): Boolean {
    val e = if (c.kind == ClassKind.ENUM_ENTRY) c.parentAsClass else c
    val bridge = cls(e, emptyMap()).nativeBridge ?: return true
    return bridgeInfo[bridge]!!.second.any { it.kotlinFqName.asString() in ORDERED }
}

private fun FnGen.lost(to: IrType, value: IrExpression?): IrClass? =
    value?.results().orEmpty().firstNotNullOfOrNull { g.lostEnum(subst(it.type), subst(to)) }

private fun FnGen.refuse(what: Any, c: IrClass): Nothing = no(needsRealEnum(what, c))

internal fun needsRealEnum(what: Any, c: IrClass) =
    "$what needs a real enum, and ${c.name} exists only in the update or is replaced by it"

/** Before the native [fn] gets its arguments. */
internal fun FnGen.noRealEnum(
    fn: IrFunction,
    targs: List<IrType?>,
    peek: ((Int) -> IrExpression?)?,
) {
    val given = given(fn, targs, peek)
    val c =
        typesOf(fn).firstNotNullOfOrNull { p ->
            given[p.symbol]?.let { g.lostEnum(it, p.defaultType) ?: ofSorted(fn, it) }
        }
            ?: fn.parameters.indices.firstNotNullOfOrNull { i ->
                // `vararg` looks at each of its elements
                val p = fn.parameters[i].takeIf { it.varargElementType == null }
                val value = peek?.invoke(i) ?: p?.defaultValue?.expression
                p?.let { lost(it.type.substitute(given), value) ?: ofList(it.type, value) }
            }
            ?: return
    refuse(nameOf(fn), c)
}

private fun typesOf(fn: IrFunction) =
    (fn as? IrConstructor)?.parentAsClass?.typeParameters.orEmpty() + fn.typeParameters

/** What the type parameters of [fn] and its class are in a call. */
internal fun FnGen.given(
    fn: IrFunction,
    targs: List<IrType?>,
    peek: ((Int) -> IrExpression?)?,
): Map<IrTypeParameterSymbol, IrType> {
    val own = typesOf(fn).zip(targs).mapNotNull { (p, t) -> t?.let { p.symbol to subst(it) } }
    val receiver = if (fn.dispatchReceiverParameter == null) null else peek?.invoke(0)
    return own.toMap() + ofReceiver(fn, receiver?.type?.let(::subst))
}

/** Its elements have to be comparable, although its type does not say so. */
private fun FnGen.ofSorted(fn: IrFunction, element: IrType): IrClass? =
    element.enumOfUpdate(g)?.takeIf {
        fn is IrConstructor &&
            fn.parentAsClass.kotlinFqName.asString() in SORTED &&
            !g.isOrdered(it)
    }

/** What the type parameters of its class are, as in `list.add(Mode.A)`. */
internal fun ofReceiver(fn: IrFunction, receiver: IrType?): Map<IrTypeParameterSymbol, IrType> {
    if (fn.dispatchReceiverParameter == null) return emptyMap()
    val c = fn.parentAsClass
    val type = (receiver as? IrSimpleType)?.asSuper(c) ?: return emptyMap()
    return c.typeParameters
        .zip(type.arguments) { p, a -> a.typeOrNull?.let { p.symbol to it } }
        .filterNotNull()
        .toMap()
}

/** `Mode.entries` is another class in an update. */
private fun FnGen.ofList(to: IrType, value: IrExpression?): IrClass? {
    if (to.classFqName?.asString() != ENUM_ENTRIES) return null
    val of = (value?.type?.let(::subst) as? IrSimpleType)?.arguments.orEmpty()
    return of.firstNotNullOfOrNull { it.typeOrNull.enumOfUpdate(g) }
}

internal fun nameOf(fn: IrFunction): Any =
    when {
        fn.kotlinFqName.asString().startsWith("kotlinx.serialization.") -> "its serializer"
        fn is IrConstructor -> fn.parentAsClass.name
        fn is IrSimpleFunction && fn.correspondingPropertySymbol != null ->
            fn.correspondingPropertySymbol!!.owner.name
        fn.name.isSpecial -> "a lambda"
        else -> fn.name
    }

/** What the function [fn] returns. */
internal fun FnGen.noRealEnumFrom(fn: IrFunction, value: IrExpression?) =
    noRealEnum(nameOf(fn), fn.returnType, value)

/** Where a variable, a property or a result has the type `Enum`, nobody knows what is in it. */
internal fun FnGen.noRealEnum(name: Any, type: IrType, value: IrExpression?) {
    lost(type, value)?.let { refuse(name, it) }
}

/** The start value of a property or field. */
internal fun FnGen.noRealEnumIn(fl: IrField, value: IrExpression?) =
    noRealEnum(fl.correspondingPropertySymbol?.owner?.name ?: fl.name, fl.type, value)

/** `if (dark) Mode.A else Other.B` has the type `Enum`, but its branches say more. */
private fun IrExpression.results(): List<IrExpression> =
    when (this) {
        is IrWhen -> branches.flatMap { it.result.results() }
        is IrContainerExpression -> (statements.lastOrNull() as? IrExpression)?.results().orEmpty()
        is IrTry -> tryResult.results() + catches.flatMap { it.result.results() }
        is IrTypeOperatorCall if operator == IrTypeOperator.IMPLICIT_CAST ->
            argument.results() + this
        else -> listOf(this)
    }

/** `x is Enum<*>` would be false for the entries of the update. */
internal fun FnGen.noEnumCheck(c: IrClass, value: IrType) {
    val name = c.kotlinFqName.asString()
    if (name in ONLY_REAL_ENUMS && g.enums.any { subst(value).canHold(it) })
        no(
            "a check for ${c.name} does not find the entries of an enum that the update changes or adds. If the value is never one, declare a narrower type for it"
        )
    if (name in ORDERED)
        g.ownEnums
            .firstOrNull { !g.isOrdered(it) && subst(value).canHold(superNames(it)) }
            ?.let { refuse("a check for ${c.name}", it) }
}

/** @param supers the names of a class and of all above it */
private fun IrType.canHold(supers: Set<String>): Boolean {
    val c = (this as? IrSimpleType)?.classifier ?: return true
    return if (c is IrTypeParameterSymbol) c.owner.superTypes.all { it.canHold(supers) }
    else (c.owner as? IrClass)?.kotlinFqName?.asString() in supers
}

/**
 * `Mode.A.hashCode()` is a function of `kotlin.Enum`, and an interface can declare `equals` again.
 * Every object has these without that.
 */
internal fun FnGen.ofAny(f: IrFunction): IrSimpleFunction? {
    val r = (f as? IrSimpleFunction)?.real() ?: return null
    val ofEnum = r.parentClassOrNull?.kotlinFqName?.asString() == "kotlin.Enum"
    if (!ofEnum && r.modality != Modality.ABSTRACT) return null
    val any = g.builtIns.anyClass.owner
    return r.allOverridden().firstOrNull { it.parent == any }
}

/**
 * For [Look.types]: what native code with a check of [value] for this class does not see, or null.
 * Not if the value cannot be an entry, as in `list as Serializable`.
 */
internal fun IrType.missingEnums(value: IrType): String? {
    val name = classFqName?.asString()
    val kind =
        when (name) {
            in ONLY_REAL_ENUMS -> "kotlin.Enum"
            in ORDERED -> UNORDERED
            else -> return null
        }
    val of = value.classFqName?.asString() ?: return kind
    return kind + Look.AND + of
}

private val ONLY_REAL_ENUMS = setOf("kotlin.Enum", "java.lang.Enum", "java.io.Serializable")
private val ORDERED = setOf("kotlin.Comparable", "java.lang.Comparable")
private val SORTED =
    listOf(
            "TreeSet",
            "TreeMap",
            "PriorityQueue",
            "concurrent.PriorityBlockingQueue",
            "concurrent.ConcurrentSkipListSet",
            "concurrent.ConcurrentSkipListMap",
        )
        .mapTo(HashSet()) { "java.util.$it" }
private const val ENUM_ENTRIES = "kotlin.enums.EnumEntries"

/** Among the names of a class: an enum that native code cannot compare, see [isOrdered]. */
internal const val UNORDERED = "no Comparable"
