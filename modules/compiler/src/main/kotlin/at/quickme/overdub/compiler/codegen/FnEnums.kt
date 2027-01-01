package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.compiler.TEMPLATES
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
 * cannot go where native code takes only those, as in `EnumMap` or `putSerializable`. An array of
 * them is no `Enum[]` and no `Comparable[]` either, see `ArrayTypes.kt`.
 */

/**
 * What native code cannot take.
 *
 * @param c the class in the update
 * @param array what the installed app expects instead of an array of [c], null if [c] is an enum
 */
internal class Lost(private val c: IrClass, private val array: ArrayShape? = null) {
    /** Which array the update makes depends on the installed app and on the rest of the module. */
    val dependsOnApp = array != null

    fun where(what: Any): String {
        val only = "${c.described()} exists only in the update or is replaced by it"
        if (array == null) return "$what needs a real enum, and $only"
        return "$what needs an $array, and $only, so the installed app cannot take an array of " +
            "it there. ${array.instead()}"
    }
}

internal fun IrClass.described() = if (name.isSpecial) "an anonymous object" else "$name"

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

/** The same for an array as [lostEnum]. */
private fun Gen.lostArray(from: IrType, to: IrType): Lost? {
    if (!jvm && !clr) return null
    if (!Keys.isOfUpdate(from, inCode = true) || Keys.isOfUpdate(to, inCode = true)) return null
    val static = from.arrayShape()!!
    val needed = to.arrayShape() ?: return null
    return if (madeFor(static).fits(needed)) null else Lost(static.element!!, needed)
}

/** @return what gets lost from a value of the type [from] to where [to] is expected */
internal fun Gen.lostEnum(from: IrType, to: IrType): Lost? {
    from.enumOfUpdate(this)?.let {
        return if (to.isOnly(ONLY_REAL_ENUMS) || to.isOnly(ORDERED) && !isOrdered(it)) Lost(it)
        else null
    }
    return lostInside(from, to) ?: lostArray(from, to)
}

/** The same for type arguments, as in `List<Mode>`. */
private fun Gen.lostInside(from: IrType, to: IrType): Lost? {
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

internal fun IrSimpleType.asSuper(c: IrClass): IrSimpleType? {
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
internal fun Gen.isOrdered(c: IrClass): Boolean = isEntryAs(c, ORDERED)

/** Whether native code finds one of the interfaces [names] at an entry of [c]. */
internal fun Gen.isEntryAs(c: IrClass, names: Set<String>): Boolean {
    val e = if (c.kind == ClassKind.ENUM_ENTRY) c.parentAsClass else c
    val bridge = cls(e, emptyMap()).nativeBridge ?: return true
    return bridgeInfo[bridge]!!.second.any { it.kotlinFqName.asString() in names }
}

/** A function of Kotlin such as `joinToString`: nobody gets the array out of it again. */
private fun IrFunction.onlyReadsArrays(): Boolean {
    fun hasArray(t: IrType): Boolean =
        t.isArray() ||
            t.isNullableArray() ||
            (t as? IrSimpleType)?.arguments.orEmpty().any { it.typeOrNull?.let(::hasArray) == true }
    return this is IrSimpleFunction && isOfKotlin() && !hasArray(returnType)
}

private fun IrExpression?.lose(how: (IrType) -> Lost?): Lost? =
    this?.results().orEmpty().firstNotNullOfOrNull { how(it.type) }

private fun FnGen.lost(to: IrType, value: IrExpression?): Lost? = value.lose {
    g.lostEnum(subst(it), subst(to))
}

/** What the parameter [p] of [fn] loses, which has the type [to] in this call. */
private fun FnGen.lostIn(fn: IrFunction, p: IrValueParameter, to: IrType, value: IrExpression?) =
    if (fn.onlyReadsArrays() && (p.type.isArray() || p.type.isNullableArray()))
        value.lose { g.lostInside(subst(it), subst(to)) }
    else lost(to, value)

private fun FnGen.lostAt(fn: IrFunction, p: IrValueParameter, to: IrType, value: IrExpression?) =
    when {
        // `vararg` looks at each of its elements
        p.varargElementType != null -> null
        else -> lostIn(fn, p, to, value) ?: ofList(p.type, value)
    }
        // `sort()` takes a `Comparable[]` and `joinToString()` an `Object[]`, whatever the type
        // argument is
        ?: value.lose { g.lostArray(subst(it), p.type) }

/** What a reference such as `all::total` already has. */
internal fun FnGen.noRealEnumBound(target: IrDeclaration?, p: IrValueParameter, e: IrExpression?) {
    val fn = (target as? IrProperty)?.getter ?: target as? IrFunction
    val lost = if (fn == null) lost(p.type, e) else lostIn(fn, p, p.type, e)
    lost?.let { refuse("a reference", it) }
}

/** The elements of [spread], which go into an array of [element]. */
internal fun FnGen.noRealEnumSpread(element: IrType, spread: IrExpression) {
    val lost = spread.lose {
        val given = (subst(it) as? IrSimpleType)?.arguments?.singleOrNull()?.typeOrNull
        given?.let { e -> g.lostEnum(e, subst(element)) }
    }
    lost?.let { refuse("an array", it) }
}

/** Before the code of [fn] is copied to here. */
internal fun FnGen.noRealEnumInlined(
    fn: IrFunction,
    p: IrValueParameter,
    to: IrType,
    value: IrExpression?,
) {
    lostIn(fn, p, to, value)?.let { refuse(nameOf(fn), it) }
}

private fun FnGen.refuse(what: Any, lost: Lost) = f.refuse(lost, what)

internal fun GFn.refuse(lost: Lost, what: Any) {
    val why = lost.where(what)
    if (lost.dependsOnApp) lacks = lacks ?: why else no(why)
}

/** Before the native [fn] gets its arguments. */
internal fun FnGen.noRealEnum(
    fn: IrFunction,
    targs: List<IrType?>,
    peek: ((Int) -> IrExpression?)?,
) {
    val given = given(fn, targs, peek)
    typesOf(fn)
        .firstNotNullOfOrNull { p ->
            given[p.symbol]?.let { g.lostEnum(it, p.defaultType) ?: ofSorted(fn, it) }
        }
        ?.let { refuse(nameOf(fn), it) }
    noRealEnumGiven(fn, targs, peek)
    noLostState(fn, targs, peek)
}

/** The same for the arguments alone. */
internal fun FnGen.noRealEnumGiven(
    fn: IrFunction,
    targs: List<IrType?>,
    peek: ((Int) -> IrExpression?)?,
) {
    val given = given(fn, targs, peek)
    for ((i, p) in fn.parameters.withIndex()) {
        val value = peek?.invoke(i) ?: p.defaultValue?.expression
        lostAt(fn, p, p.type.substitute(given), value)?.let { refuse(nameOf(fn), it) }
    }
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
private fun FnGen.ofSorted(fn: IrFunction, element: IrType): Lost? =
    element
        .enumOfUpdate(g)
        ?.takeIf {
            fn is IrConstructor &&
                fn.parentAsClass.kotlinFqName.asString() in SORTED &&
                !g.isOrdered(it)
        }
        ?.let { Lost(it) }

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
private fun FnGen.ofList(to: IrType, value: IrExpression?): Lost? {
    if (to.classFqName?.asString() != ENUM_ENTRIES) return null
    val of = (value?.type?.let(::subst) as? IrSimpleType)?.arguments.orEmpty()
    return of.firstNotNullOfOrNull { it.typeOrNull.enumOfUpdate(g)?.let { c -> Lost(c) } }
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

/**
 * Whether [results] finds what is in [v], wherever its value goes. An array that never leaves the
 * update can then have any type.
 */
internal fun isSeenThrough(v: IrVariable): Boolean {
    if (v.isVar || v.initializer == null || !v.type.isArray() && !v.type.isNullableArray())
        return false
    // What comes out of the array has the type of its elements, and nobody looks at it again. In a
    // `List<Enum<*>>` there can be an entry.
    val element = (v.type as IrSimpleType).arguments.single().typeOrNull as? IrSimpleType
    val c = v.type.arrayShape()?.element ?: return true
    return element?.arguments.isNullOrEmpty() &&
        c.kotlinFqName.asString() !in ONLY_REAL_ENUMS + ORDERED
}

/** After `if (x is Page)`, an entry of an enum or an array that `x` started with is not in it. */
private fun IrExpression.canBe(type: IrType): Boolean {
    val from = this.type.classOrNull?.owner ?: return true
    val to = type.classOrNull?.owner ?: return true
    val isFinal =
        from.kind == ClassKind.ENUM_CLASS ||
            from.kind == ClassKind.ENUM_ENTRY ||
            this.type.isArray() ||
            this.type.isNullableArray()
    return !isFinal ||
        to.kotlinFqName.asString() in ONLY_REAL_ENUMS + ORDERED + "java.lang.Object" ||
        from.isSubclassOf(to) ||
        to.isSubclassOf(from)
}

/**
 * `if (dark) Mode.A else Other.B` has the type `Enum`, but its branches say more. So does what a
 * cast, `!!` or a `val` had before.
 */
internal fun IrExpression.results(
    known: MutableMap<IrVariable, List<IrExpression>> = HashMap()
): List<IrExpression> =
    when (this) {
        is IrWhen -> branches.flatMap { it.result.results(known) }.distinct()
        is IrContainerExpression ->
            (statements.lastOrNull() as? IrExpression)?.results(known).orEmpty()
        is IrTry ->
            (tryResult.results(known) + catches.flatMap { it.result.results(known) }).distinct()
        is IrTypeOperatorCall if operator in CASTS ->
            argument.results(known).filter { it.canBe(typeOperand) } + this
        is IrCall if symbol.owner.name.asString() == "CHECK_NOT_NULL" ->
            arguments[0]!!.results(known) + this
        is IrGetValue -> {
            val v = (symbol.owner as? IrVariable)?.takeIf { !it.isVar }
            // every use starts with all of it: only the one behind `is Page` cannot be an entry
            v?.let { known.getOrPut(it) { it.initializer?.results(known).orEmpty() } }.orEmpty() +
                this
        }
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
            ?.let { refuse("a check for ${c.name}", Lost(it)) }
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

/** Overdub has its own version of some of them. */
private val KOTLIN = listOf("kotlin.", "$TEMPLATES.")

internal fun IrFunction.isOfKotlin(): Boolean {
    val name = kotlinFqName.asString()
    return KOTLIN.any { name.startsWith(it) }
}

internal val CASTS =
    setOf(IrTypeOperator.IMPLICIT_CAST, IrTypeOperator.CAST, IrTypeOperator.SAFE_CAST)
internal val ONLY_REAL_ENUMS = setOf("kotlin.Enum", "java.lang.Enum", "java.io.Serializable")
internal val ORDERED = setOf("kotlin.Comparable", "java.lang.Comparable")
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
