package at.quickme.overdub.compiler.codegen

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*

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
    val name = fn.kotlinFqName.asString().replace(".<init>", "")
    val types = targs.filterNotNull()
    val given = fn.parameters.indices.mapNotNull { peek?.invoke(it) }
    val saved =
        when {
            name == "$SAVEABLE.rememberSaveable" ->
                // with a saver of its own, only what that makes of the value counts
                if (given.any { it.isSaver() }) return else types
            name in SAVERS ->
                types.drop(1) + given.firstOrNull()?.returned().orEmpty().map { it.type }
            SAVING.any { name.startsWith(it) } ->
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

/** Not the one that `rememberSaveable` has without an argument. */
private fun IrExpression.isSaver(): Boolean {
    if (type.classFqName?.asString() != "$SAVEABLE.Saver" || this is IrConst) return false
    return this !is IrComposite &&
        (this as? IrCall)?.symbol?.owner?.kotlinFqName?.asString() != "$SAVEABLE.autoSaver"
}

/** What comes out of the first lambda of a saver, such as `{ listOf(it.mode, it.text) }`. */
private fun IrExpression.returned(): List<IrExpression> {
    val lambda = (this as? IrFunctionExpression)?.function ?: return emptyList()
    val last = lambda.body?.statements?.lastOrNull()
    return ((last as? IrReturn)?.value ?: last as? IrExpression)?.elements().orEmpty()
}

/** `mapOf("mode" to mode)` can have the type `Map<String, Any>`, but its parts say more. */
private fun IrExpression.elements(): List<IrExpression> =
    when (this) {
        is IrVararg ->
            elements.flatMap {
                (if (it is IrSpreadElement) it.expression else it as IrExpression).elements()
            }
        is IrCall if symbol.owner.kotlinFqName.asString() in PUTS_TOGETHER ->
            arguments.filterNotNull().flatMap { it.elements() } + this
        is IrTypeOperatorCall -> argument.elements() + this
        else -> listOf(this)
    }

private const val SAVEABLE = "androidx.compose.runtime.saveable"
private val SAVERS = listOf("Saver", "listSaver", "mapSaver").map { "$SAVEABLE.$it" }
private val SAVING =
    listOf(
        "androidx.lifecycle.SavedStateHandle",
        "androidx.core.os.bundleOf",
        "androidx.savedstate.SavedStateWriter.put",
        "android.os.Bundle.put",
        "android.content.Intent.put",
    )
private val PUTS_TOGETHER =
    listOf("listOf", "listOfNotNull", "arrayListOf", "mutableListOf", "mapOf", "mutableMapOf").map {
        "kotlin.collections.$it"
    } + "kotlin.to"
