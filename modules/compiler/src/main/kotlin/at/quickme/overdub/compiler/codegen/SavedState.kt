package at.quickme.overdub.compiler.codegen

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * Android keeps what the UI saves in a `Bundle`. An entry of an enum in an update is no
 * `Serializable`, so `rememberSaveable` throws at once. An object of a class that is one goes in,
 * and the app crashes when Android writes the `Bundle`, because the object belongs to the
 * interpreter.
 */
internal class SavedState(private val g: Gen, private val isHotReload: Boolean) {
    /** A class whose objects cannot be saved, among what is in a value of the [type]. */
    fun lost(type: IrType, seen: MutableSet<IrClass> = HashSet()): IrClass? {
        if (type.isFunctionOrKFunction()) return null
        val c = type.classOrNull?.owner ?: return null
        if (type.enumOfUpdate(g) != null) return c
        // That only happens in the background, and hot reload is for what one sees at once.
        if (!isHotReload && seen.add(c) && c.isStored()) {
            if (g.isInterp(c) || g.extended[c]?.added?.isNotEmpty() == true) return c
            if (g.isApp(c) || g.isOther(c))
                c.properties
                    .mapNotNull { it.backingField?.type }
                    .firstNotNullOfOrNull { lost(it, seen) }
                    ?.let {
                        return it
                    }
        }
        return (type as IrSimpleType).arguments.firstNotNullOfOrNull { a ->
            a.typeOrNull?.let { lost(it, seen) }
        }
    }

    private fun IrClass.isStored() =
        getAllSuperclasses().any { it.kotlinFqName.asString() in STORED }

    private companion object {
        val STORED = setOf("java.io.Serializable", "android.os.Parcelable")
    }
}

/** Before the native [fn] gets its arguments. */
internal fun FnGen.noLostState(
    fn: IrFunction,
    targs: List<IrType?>,
    peek: ((Int) -> IrExpression?)?,
) {
    val state = g.savedState ?: return
    val name = fn.kotlinFqName.asString()
    val types = targs.filterNotNull()
    val given = fn.parameters.indices.mapNotNull { peek?.invoke(it) }
    val saved =
        when {
            // with a saver of its own, only what that makes of the value counts
            name in REMEMBERS -> given.firstNotNullOfOrNull { it.savedBySaver() } ?: types
            name in SAVERS -> types.drop(1) + given.firstOrNull()?.returned().orEmpty()
            name in SAVING || PUTTING.any { name.startsWith(it) } ->
                types + given.flatMap { e -> e.elements().map { it.type } }
            else -> return
        }
    val lost = saved.firstNotNullOfOrNull { state.lost(subst(it)) } ?: return
    val what = lost.described()
    val instead =
        if (lost.kind == ClassKind.ENUM_CLASS || lost.kind == ClassKind.ENUM_ENTRY)
            "Save the name of the entry, for example with a Saver"
        else "Save its values one by one, for example with a listSaver"
    f.lacks =
        f.lacks
            ?: ("${nameOf(fn)} saves a value of $what, which the update adds or changes. Android " +
                "cannot keep it, and the app would crash. $instead")
}

/**
 * What a saver makes of a value. Null if this is none, or the one that `rememberSaveable` has
 * without an argument: that saves the value as it is.
 */
private fun IrExpression.savedBySaver(): List<IrType>? {
    if (this is IrConst || this is IrComposite) return null
    val all = results().map { it.start() }
    if (all.any { it.isAutoSaver() }) return null
    return all.firstNotNullOfOrNull { e ->
        val type = e.type as? IrSimpleType ?: return@firstNotNullOfOrNull null
        val saver = type.saver() ?: return@firstNotNullOfOrNull null
        listOfNotNull(saver.arguments.getOrNull(1)?.typeOrNull)
    }
}

private fun IrExpression.isAutoSaver() =
    (this as? IrCall)?.symbol?.owner?.kotlinFqName?.asString() == "$SAVEABLE.autoSaver"

/** The type `Saver<…>` of an object that is one. */
private fun IrSimpleType.saver(): IrSimpleType? {
    val c = classOrNull?.owner ?: return null
    val saver =
        (sequenceOf(c) + c.getAllSuperclasses()).firstOrNull {
            it.kotlinFqName.asString() == "$SAVEABLE.Saver"
        } ?: return null
    return asSuper(saver)
}

/** What is in a `val` of the app. */
private fun IrExpression.start(): IrExpression {
    val p = (this as? IrCall)?.symbol?.owner?.correspondingPropertySymbol?.owner ?: return this
    if (p.isVar || p.getter?.isDefaultAccessor() != true) return this
    return p.backingField?.initializer?.expression ?: this
}

/** What comes out of the first function of a saver, such as `{ listOf(it.mode, it.text) }`. */
private fun IrExpression.returned(): List<IrType> {
    val fn =
        when (this) {
            is IrFunctionExpression -> function
            is IrFunctionReference -> symbol.owner
            is IrRichFunctionReference -> invokeFunction
            else ->
                return listOfNotNull((type as? IrSimpleType)?.arguments?.lastOrNull()?.typeOrNull)
        }
    return fn.returned(HashSet())
}

/** @param seen also those that this one calls for its result */
private fun IrFunction.returned(seen: MutableSet<IrFunction>): List<IrType> {
    if (!seen.add(this)) return emptyList()
    val values = ArrayList<IrExpression>()
    body?.acceptChildrenVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitReturn(expression: IrReturn) {
                super.visitReturn(expression)
                if (expression.returnTargetSymbol == symbol) values += expression.value
            }
        }
    )
    return values
        .flatMap { it.elements() }
        .flatMap { e -> (e as? IrCall)?.symbol?.owner?.returned(seen).orEmpty() + e.type } +
        returnType
}

/** `mapOf("mode" to mode)` can have the type `Map<String, Any>`, but its parts say more. */
private fun IrExpression.elements(): List<IrExpression> =
    when (this) {
        is IrVararg ->
            elements.flatMap {
                (if (it is IrSpreadElement) it.expression else it as IrExpression).elements()
            }
        is IrCall if putsTogether() -> arguments.filterNotNull().flatMap { it.elements() } + this
        else ->
            results().flatMap {
                if (it !== this && (it as? IrCall)?.putsTogether() == true) it.elements()
                else listOf(it)
            }
    }

private fun IrCall.putsTogether() = symbol.owner.kotlinFqName.asString() in PUTS_TOGETHER

private const val SAVEABLE = "androidx.compose.runtime.saveable"
private val SAVERS = setOf("Saver", "listSaver", "mapSaver").map { "$SAVEABLE.$it" }
private val REMEMBERS =
    setOf("$SAVEABLE.rememberSaveable", "androidx.lifecycle.viewmodel.compose.saveable")
private val SAVING =
    setOf("<init>", "set", "getStateFlow", "getMutableStateFlow", "getLiveData").map {
        "androidx.lifecycle.SavedStateHandle.$it"
    } + "androidx.core.os.bundleOf"
private val PUTTING =
    listOf(
        "androidx.savedstate.SavedStateWriter.put",
        "android.os.Bundle.put",
        "android.content.Intent.put",
    )
private val PUTS_TOGETHER =
    setOf("listOf", "listOfNotNull", "arrayListOf", "mutableListOf", "mapOf", "mutableMapOf").map {
        "kotlin.collections.$it"
    } + "kotlin.to"
