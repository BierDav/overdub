@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.JVM_NAME
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.fileClassOf
import at.quickme.overdub.compiler.textIn
import org.jetbrains.kotlin.builtins.jvm.JavaToKotlinClassMap
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.load.java.JvmAbi
import org.jetbrains.kotlin.name.FqName

private val OVERLOADS = FqName("kotlin.jvm.JvmOverloads")
private val STATIC = FqName("kotlin.jvm.JvmStatic")

/**
 * How compiled code calls a function: `sample.PricesKt.price(kotlin.Int)` on the JVM. Such a call
 * can look the same as before and still mean another function in the new version.
 */
internal data class Call(val name: String, val parameters: List<String>, val result: String) {
    private val takesMore
        get() =
            parameters.lastOrNull()?.let { it.startsWith(ARRAY) || it.endsWith("Array") } == true

    /** Whether Java could choose this one for the same arguments. */
    fun fitsLike(other: Call) =
        name == other.name &&
            (parameters.size == other.parameters.size || takesMore || other.takesMore)

    override fun toString() = if (result == "") name else "$name(${parameters.joinToString()})"

    companion object {
        const val ARRAY = "Array of "
    }
}

/**
 * All calls that lead to [f], which can also be a member that its class only inherits.
 *
 * Kotlin makes more functions than the source has: for `@JvmOverloads`, and a constructor without
 * parameters if all of them have a default value.
 */
internal fun callsOf(f: IrFunction, jvm: Boolean): List<Call> {
    if (!jvm) return listOf(Call(Keys.fn(f), emptyList(), ""))
    val code = (f as? IrSimpleFunction)?.real() ?: f
    val all = code.parameters.filter { it.kind != IrParameterKind.DispatchReceiver }
    val optional = all.filter { it.defaultValue != null }
    val leftOut =
        when {
            code.hasAnnotation(OVERLOADS) -> 0..optional.size
            code.needsNoArguments() -> listOf(0, optional.size)
            else -> listOf(0)
        }
    val result =
        if (code is IrConstructor) "new"
        else if (code.isSuspend) "suspend" else type(code.returnType)
    return placesOf(f).flatMap { place ->
        leftOut.map { n ->
            Call(
                "$place.${code.nameForJava()}",
                (all - optional.takeLast(n).toSet()).map { type(it.type) },
                result,
            )
        }
    }
}

/** Whether Java can leave out arguments. */
internal fun IrFunction.hasOverloads() = hasAnnotation(OVERLOADS) || needsNoArguments()

private fun IrFunction.needsNoArguments(): Boolean {
    if (this !is IrConstructor || !isPrimary || parameters.isEmpty()) return false
    val c = parentAsClass
    return visibility != DescriptorVisibilities.PRIVATE &&
        parameters.all { it.defaultValue != null } &&
        !c.isValue &&
        c.constructors.none { it.parameters.isEmpty() }
}

private fun placesOf(f: IrFunction): List<String> {
    val c = f.parent as? IrClass ?: return listOf(fileClassOf(f.outerFile()!!))
    val own = c.kotlinFqName.asString()
    val isAlsoOutside = c.isCompanion && f.hasAnnotation(STATIC)
    return if (isAlsoOutside) listOf(own, c.parentAsClass.kotlinFqName.asString()) else listOf(own)
}

private fun IrFunction.nameForJava(): String {
    val p = (this as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
    val name = p?.name?.asString()
    return textIn(JVM_NAME)
        ?: when {
            name == null -> this.name.asString()
            p.getter === this -> JvmAbi.getterName(name)
            else -> JvmAbi.setterName(name)
        }
}

/** As much of a type as the JVM knows. `String` and `String?` are the same there. */
private fun type(t: IrType, isNullable: Boolean = false): String {
    val c = (t as? IrSimpleType)?.classifier
    val canBeNull = isNullable || t.isMarkedNullable()
    if (c is IrTypeParameterSymbol)
        return c.owner.superTypes.firstOrNull()?.let { type(it, canBeNull) } ?: "java.lang.Object"
    if (c !is IrClassSymbol) return "java.lang.Object"
    val name = c.owner.kotlinFqName
    if (t.isArray() || t.isNullableArray())
        return Call.ARRAY +
            ((t as IrSimpleType).arguments[0].typeOrNull?.let { type(it, true) }
                ?: "java.lang.Object")
    val isPlain = t.makeNotNull().isPrimitiveType() || c.owner.isValue || t.makeNotNull().isUnit()
    if (isPlain) return name.asString() + if (canBeNull) "?" else ""
    return JavaToKotlinClassMap.mapKotlinToJava(name.toUnsafe())?.asFqNameString()
        ?: name.asString()
}

/**
 * What the installed code of another module could contain or rely on without a way for an update to
 * change it. Null if only the inside of functions is different.
 *
 * @param others where a function that is gone could be now. The compiled code of its callers can
 *   look the same as before.
 */
internal fun changedOutside(
    old: Exports,
    now: Exports,
    others: List<Part>,
    canLeaveOut: (String) -> Boolean = { true },
): String? {
    for ((k, f) in old.functions) {
        val new = now.functions[k]
        if (new == null && others.any { k in it.exports.functions }) return k
        if (new != null && (new.sig != f.sig || new.content != f.content)) return k
    }
    for ((k, f) in old.defaults) if (
        now.defaults[k]?.let { it.content == f.content } == false &&
            canLeaveOut(k.substringBeforeLast('#'))
    )
        return "the default value $k"
    for (k in old.classes.keys) if (k !in now.classes) return k
    for ((call, f) in old.calls) {
        val new = now.calls[call]
        if (new != null && new != f || new == null && others.any { call in it.exports.calls })
            return "the meaning of the call $call"
    }
    return null
}

/**
 * Java looks for the function that fits best when it is compiled. So its code can call another one
 * as soon as one is added or gone, although nobody has touched it.
 */
internal fun changedForJava(old: Exports, now: Exports, others: List<Part>): String? {
    fun find(some: Exports, all: Exports): String? {
        val names = all.calls.keys.groupBy { it.name }
        return (some.calls.keys - all.calls.keys)
            .firstOrNull { x -> names[x.name].orEmpty().any(x::fitsLike) }
            ?.let { "which function a call of ${it.name} means" }
    }
    // Java can only leave out an argument with a function that Kotlin has made for it.
    val shorter =
        old.calls.entries
            .groupBy({ it.value }, { it.key.parameters.size })
            .filterValues { it.distinct().size > 1 }
    return changedOutside(old, now, others) { it in shorter } ?: find(old, now) ?: find(now, old)
}
