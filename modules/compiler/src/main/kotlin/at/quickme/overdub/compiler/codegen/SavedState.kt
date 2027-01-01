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
                types +
                    HashSet<IrElement>()
                        .let { seen -> given.flatMap { it.elements(seen) } }
                        .map { it.type }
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
    val all = origins(HashSet())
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

/**
 * This expression and all that its value can come from: through a `val`, a getter, a branch or a
 * function of the app. A type further back says more, because `mapOf("mode" to mode)` can be a
 * `Map<String, Any>` at the end.
 *
 * @param seen also keeps this short if many lists use the same one
 */
private fun IrExpression.origins(seen: MutableSet<IrElement>): List<IrExpression> =
    results().flatMap { e ->
        if (seen.add(e)) e.before().flatMap { it.origins(seen) } + e else emptyList()
    }

private fun IrExpression.before(): List<IrExpression> =
    when (this) {
        is IrGetValue -> listOfNotNull((symbol.owner as? IrVariable)?.initializer)
        is IrGetField -> listOfNotNull(symbol.owner.initializer?.expression)
        is IrCall -> symbol.owner.values()
        else -> emptyList()
    }

/** What a function returns. */
private fun IrFunction.values(): List<IrExpression> {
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
}

/** What comes out of the first function of a saver, such as `{ listOf(it.mode, it.text) }`. */
private fun IrExpression.returned(): List<IrType> {
    val seen = HashSet<IrElement>()
    return origins(seen).flatMap { e ->
        val fn =
            when (e) {
                is IrFunctionExpression -> e.function
                is IrFunctionReference -> e.symbol.owner
                is IrRichFunctionReference -> e.invokeFunction
                else -> null
            }
        fn?.values().orEmpty().flatMap { it.elements(seen) }.map { it.type } +
            listOfNotNull(
                fn?.returnType ?: (e.type as? IrSimpleType)?.arguments?.lastOrNull()?.typeOrNull
            )
    }
}

/** What is in a value, with the parts of a list or map that the app puts together. */
private fun IrExpression.elements(seen: MutableSet<IrElement>): List<IrExpression> =
    when (this) {
        is IrVararg ->
            elements.flatMap {
                (if (it is IrSpreadElement) it.expression else it as IrExpression).elements(seen)
            }
        else ->
            origins(seen).flatMap { e ->
                if (e is IrCall && e.putsTogether())
                    e.arguments.filterNotNull().flatMap { it.elements(seen) } + e
                else listOf(e)
            }
    }

private fun IrCall.putsTogether() = symbol.owner.kotlinFqName.asString() in PUTS_TOGETHER

private const val SAVEABLE = "androidx.compose.runtime.saveable"
private val SAVERS = setOf("Saver", "listSaver", "mapSaver").map { "$SAVEABLE.$it" }
private val REMEMBERS =
    setOf("$SAVEABLE.rememberSaveable", "androidx.lifecycle.viewmodel.compose.saveable")
/** With `getLiveData("mode")` too: the handle saves what one sets there later. */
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
    setOf(
            "listOf",
            "listOfNotNull",
            "arrayListOf",
            "mutableListOf",
            "setOf",
            "mapOf",
            "mutableMapOf",
            "hashMapOf",
            "linkedMapOf",
            "plus",
            "toMap",
            "toList",
        )
        .map { "kotlin.collections.$it" } + listOf("kotlin.to", "kotlin.arrayOf")
