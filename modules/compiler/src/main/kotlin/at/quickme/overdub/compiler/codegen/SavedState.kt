package at.quickme.overdub.compiler.codegen

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * Android keeps what the UI saves in a `Bundle`. In an app of beta.10 or before, an entry of an
 * enum in an update is no `Serializable`, so `rememberSaveable` throws at once. An object of a
 * class that is one goes in, and the app crashes when Android writes the `Bundle`, because the
 * object belongs to the interpreter.
 *
 * @param savesEntries whether the runtime in the app can save an entry
 */
internal class SavedState(
    private val g: Gen,
    private val savesEntries: Boolean,
    private val isHotReload: Boolean,
) {
    /** A class whose objects cannot be saved, among what is in a value of the [type]. */
    fun lost(type: IrType, seen: MutableSet<IrClass> = HashSet()): IrClass? {
        if (type.isFunctionOrKFunction()) return null
        val c = type.classOrNull?.owner ?: return null
        if (type.enumOfUpdate(g) != null)
            return c.takeUnless { savesEntries && g.isSerializable(it) }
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
}

/** Whether Android can keep its objects, as long as an update does not change it. */
internal fun IrClass.isStored() = getAllSuperclasses().any { it.kotlinFqName.asString() in STORED }

/** Whether this is so for the entries of the enum [c], which is in the update. */
internal fun Gen.isSerializable(c: IrClass) = isEntryAs(c, setOf("java.io.Serializable"))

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
    val values = Values()
    val saved =
        when {
            // with a saver of its own, only what that makes of the value counts
            name in REMEMBERS ->
                given.firstNotNullOfOrNull { it.savedBySaver(values) }
                    ?: (types +
                        given
                            .lastOrNull { it.type.isFunctionOrKFunction() }
                            ?.let(values::returned)
                            .orEmpty())
            name in SAVERS -> types.drop(1) + given.firstOrNull()?.let(values::returned).orEmpty()
            name in SAVING || PUTTING.any { name.startsWith(it) } ->
                types + given.flatMap(values::parts).map { it.type }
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
private fun IrExpression.savedBySaver(values: Values): List<IrType>? {
    if (this is IrConst || this is IrComposite) return null
    val all = values.of(this)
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
 * Where values come from: through a `val`, a getter, a branch or a function of the app. A type
 * further back says more, because `mapOf("mode" to mode)` can be a `Map<String, Any>` at the end.
 * It looks at each expression once, so that lists of the same lists do not take for ever.
 */
private class Values {
    private val origins = HashMap<IrElement, Set<IrExpression>>()
    private val parts = HashMap<IrElement, Set<IrExpression>>()

    /** [e] and all that its value can be. */
    fun of(e: IrExpression): Set<IrExpression> =
        origins.once(e) {
            when (e) {
                is IrWhen -> e.branches.flatMap { of(it.result) }
                is IrContainerExpression ->
                    (e.statements.lastOrNull() as? IrExpression)?.let(::of).orEmpty()
                is IrTry -> of(e.tryResult) + e.catches.flatMap { of(it.result) }
                // behind `as? String` is no entry of an enum
                is IrTypeOperatorCall if e.operator in CASTS ->
                    of(e.argument).filter { it.fits(e.typeOperand) } + e
                else -> e.before().flatMap(::of) + e
            }
        }

    /** What is in the value of [e], with the parts of a list or map that the app puts together. */
    fun parts(e: IrExpression): Set<IrExpression> =
        parts.once(e) {
            if (e is IrVararg)
                e.elements.flatMap {
                    parts(if (it is IrSpreadElement) it.expression else it as IrExpression)
                }
            else
                of(e).flatMap { o ->
                    if (o is IrCall && o.putsTogether())
                        o.arguments.filterNotNull().flatMap {
                            if (it is IrFunctionExpression) filled(it.function) else parts(it)
                        } + o
                    else listOf(o)
                }
        }

    /** What `buildMap { put("mode", mode) }` puts into the map. */
    private fun filled(f: IrFunction): List<IrExpression> {
        val all = ArrayList<IrExpression>()
        f.body?.acceptChildrenVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitCall(expression: IrCall) {
                    super.visitCall(expression)
                    val to = (expression.arguments.firstOrNull() as? IrGetValue)?.symbol?.owner
                    if (to != null && to == f.parameters.firstOrNull())
                        if (expression.symbol.owner.name.asString() in FILLING)
                            all += expression.arguments.drop(1).filterNotNull()
                }
            }
        )
        return all.flatMap(::parts)
    }

    /** What comes out of a function such as `{ listOf(it.mode, it.text) }`. */
    fun returned(e: IrExpression): List<IrType> =
        of(e).flatMap { o ->
            val fn = o.function()
            fn?.values().orEmpty().flatMap(::parts).map { it.type } +
                listOfNotNull(
                    fn?.returnType ?: (o.type as? IrSimpleType)?.arguments?.lastOrNull()?.typeOrNull
                )
        }

    /**
     * What calls itself has nothing of its own the second time. If functions call each other in a
     * circle, the result for one in the middle can lack something. Then the check misses it.
     */
    private fun MutableMap<IrElement, Set<IrExpression>>.once(
        e: IrExpression,
        find: () -> Iterable<IrExpression>,
    ): Set<IrExpression> {
        this[e]?.let {
            return it
        }
        this[e] = emptySet()
        return find().toSet().also { this[e] = it }
    }
}

private fun IrExpression.before(): List<IrExpression> =
    when (this) {
        is IrGetValue ->
            listOfNotNull((symbol.owner as? IrVariable)?.takeIf { !it.isVar }?.initializer)
        is IrGetField -> listOfNotNull(symbol.owner.takeIf { it.isFinal }?.initializer?.expression)
        is IrCall ->
            if (symbol.owner.name.asString() == "CHECK_NOT_NULL") arguments.filterNotNull()
            else if (symbol.owner.kotlinFqName.asString() in RUNNING)
                arguments.lastOrNull()?.function()?.values().orEmpty()
            else symbol.owner.values()
        else -> emptyList()
    }

private fun IrExpression.function(): IrFunction? =
    when (this) {
        is IrFunctionExpression -> function
        is IrFunctionReference -> symbol.owner
        is IrRichFunctionReference -> invokeFunction
        else -> null
    }

/** Whether this value can be one of the [type]. */
private fun IrExpression.fits(type: IrType): Boolean {
    val from = this.type.classOrNull?.owner ?: return true
    val to = type.classOrNull?.owner ?: return true
    fun isFinal(c: IrClass) = c.modality == Modality.FINAL || c.isEnumClass
    // otherwise a class below both can be there
    return !isFinal(from) && !isFinal(to) ||
        to.kotlinFqName.asString() in ONLY_REAL_ENUMS + ORDERED + "java.lang.Object" ||
        from.isSubclassOf(to) ||
        to.isSubclassOf(from)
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

private fun IrCall.putsTogether() = symbol.owner.kotlinFqName.asString() in PUTS_TOGETHER

/**
 * What of these [classes] can be in the saved state of Android. Two updates with the same names can
 * read what the other one has saved: an entry of an enum by its name, and an object of one of the
 * other classes is in none of the two.
 */
internal fun savedNames(classes: Iterable<IrClass>): Set<String> =
    classes
        .filter { it.isEnumClass || it.isStored() }
        .mapTo(HashSet()) { c ->
            val entries = c.declarations.filterIsInstance<IrEnumEntry>().map { it.name.asString() }
            "${c.kotlinFqName}: ${entries.sorted()}"
        }

/** A function of the runtime, which that of beta.10 does not have. */
internal const val OVERDUB_SAVED = "overdubSaved"

/** What a store build says if its runtime can save an entry of an enum in an update. */
internal const val SAVED_ENTRIES = "savedEntries"

private val STORED = setOf("java.io.Serializable", "android.os.Parcelable")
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
            "buildList",
            "buildMap",
            "buildSet",
            "toList",
        )
        .map { "kotlin.collections.$it" } +
        listOf(
            "kotlin.to",
            "kotlin.arrayOf",
            "kotlin.apply",
            "kotlin.also",
            "androidx.compose.runtime.mutableStateOf",
        )
/** They return what the function returns. Compose has put the first one around every lambda. */
private val RUNNING =
    setOf(
        "androidx.compose.runtime.cache",
        "androidx.compose.runtime.remember",
        "kotlin.let",
        "kotlin.run",
        "kotlin.with",
    )
private val FILLING = setOf("add", "addAll", "plusAssign", "put", "putAll", "set")
