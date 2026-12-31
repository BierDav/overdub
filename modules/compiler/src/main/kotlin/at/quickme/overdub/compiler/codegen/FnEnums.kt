package at.quickme.overdub.compiler.codegen

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*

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

/** @return the enum in [from] whose entries cannot be where the type [to] is */
private fun FnGen.lost(to: IrType, from: IrType?): IrClass? {
    val found = from?.let(::subst) as? IrSimpleType ?: return null
    found.enumOfUpdate(g)?.let {
        return if (to.isOnly(ONLY_REAL_ENUMS) || to.isOnly(ORDERED) && !isOrdered(it)) it else null
    }
    val expected = to as? IrSimpleType ?: return null
    // `List<Enum<*>>`, and `EnumEntries<*>`, which is another class in an update
    val of = found.arguments.map { it.typeOrNull }
    if (expected.classFqName?.asString() == ENUM_ENTRIES)
        return of.firstNotNullOfOrNull { it.enumOfUpdate(g) }
    if (expected.arguments.size != of.size) return null
    return expected.arguments.zip(of).firstNotNullOfOrNull { (t, f) ->
        t.typeOrNull?.let { lost(it, f) }
    }
}

/**
 * Whether native code can compare the entries. A new enum with an interface may only have a class
 * without that.
 */
private fun FnGen.isOrdered(c: IrClass): Boolean {
    val e = if (c.kind == ClassKind.ENUM_ENTRY) c.parentAsClass else c
    val bridge = g.cls(e, emptyMap()).nativeBridge ?: return true
    return g.bridgeInfo[bridge]!!.second.any { it.kotlinFqName.asString() in ORDERED }
}

private fun FnGen.refuse(what: Any, c: Any): Nothing =
    no("$what needs a real enum, and $c exists only in the update or is replaced by it")

/** Before the native [fn] gets its arguments. */
internal fun FnGen.noRealEnum(
    fn: IrFunction,
    targs: List<IrType?>,
    peek: ((Int) -> IrExpression?)?,
) {
    if (peek == null) noEnumReference(fn)
    val types = (fn as? IrConstructor)?.parentAsClass?.typeParameters.orEmpty() + fn.typeParameters
    val c =
        types.zip(targs).firstNotNullOfOrNull { (p, t) -> lost(p.defaultType, t) }
            ?: fn.parameters.indices.firstNotNullOfOrNull { i ->
                // `vararg` looks at each of its elements
                fn.parameters[i]
                    .takeIf { it.varargElementType == null }
                    ?.let { p ->
                        peek?.invoke(i)?.results().orEmpty().firstNotNullOfOrNull {
                            lost(p.type, it.type)
                        }
                    }
            }
            ?: return
    refuse(nameOf(fn), c.name)
}

private fun nameOf(fn: IrFunction): Any =
    when {
        fn.kotlinFqName.asString().startsWith("kotlinx.serialization.") -> "its serializer"
        fn is IrConstructor -> fn.parentAsClass.name
        fn is IrSimpleFunction && fn.correspondingPropertySymbol != null ->
            fn.correspondingPropertySymbol!!.owner.name
        fn.name.isSpecial -> "a lambda"
        else -> fn.name
    }

/** Nobody knows what calls [fn] as a lambda or through a reference such as `::show`. */
internal fun FnGen.noEnumReference(fn: IrFunction) {
    if (g.hasEnums && fn.parameters.any { it.type.isOnly(ENUM) }) refuse(nameOf(fn), "an enum")
}

/** What the function [fn] returns. */
internal fun FnGen.noRealEnumFrom(fn: IrFunction, value: IrExpression?) =
    noRealEnum(nameOf(fn), fn.returnType, value)

/** Where a variable, a property or a result has the type `Enum`, nobody knows what is in it. */
internal fun FnGen.noRealEnum(name: Any, type: IrType, value: IrExpression?) {
    if (type.isOnly(ENUM))
        value
            ?.results()
            .orEmpty()
            .firstNotNullOfOrNull { lost(type, it.type) }
            ?.let {
                refuse(name, it.name)
            }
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
        is IrTypeOperatorCall if operator == IrTypeOperator.IMPLICIT_CAST -> argument.results()
        else -> listOf(this)
    }

/** `x is Enum<*>` would be false for the entries of the update. */
internal fun FnGen.noEnumCheck(c: IrClass) {
    if (c.kotlinFqName.asString() in ONLY_REAL_ENUMS && g.hasEnums)
        no(
            "a check for ${c.name} does not find the entries of an enum that the update changes or adds"
        )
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

private val ENUM = setOf("kotlin.Enum", "java.lang.Enum")
internal val ONLY_REAL_ENUMS = ENUM + "java.io.Serializable"
private val ORDERED = setOf("kotlin.Comparable", "java.lang.Comparable")
private const val ENUM_ENTRIES = "kotlin.enums.EnumEntries"
