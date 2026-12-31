package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Extended
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.isInsideCode
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.FqName

/**
 * A reference such as `this::onEvent`. One that an update creates is not equal to one that the
 * installed app creates.
 *
 * @param key of the function or property, the same in all code
 * @param place as "File.kt:12"
 * @param isCompared whether it goes to something like `remove` or `==`, which looks for an equal
 *   one
 */
internal data class Reference(
    val key: String,
    val name: String,
    val place: String,
    val isCompared: Boolean,
)

/**
 * Finds the references that are both in the update and in code that it does not change.
 *
 * @param classes those that exist only in the update
 */
internal class References(private val classes: Set<IrClass>) {
    /** Of inline functions and default values, which belong to each caller. */
    private val shared = HashMap<IrElement, List<Reference>>()

    /** Not those of inline functions themselves: every caller has them. */
    private fun of(items: Collection<Item>) =
        items
            .filter { it.fn?.isInline != true }
            .flatMap { of(checkNotNull(it.fn ?: it.e), it.owner) }

    /** @param at the declaration that [code] belongs to */
    private fun of(code: IrElement, at: IrDeclaration): List<Reference> {
        val file = at.fileOrNull ?: return emptyList()
        return Finder(file).also { code.acceptVoid(it) }.found
    }

    /** @param changed code that the update has a new version of */
    fun inUpdate(
        changed: Collection<Item>,
        properties: Set<IrProperty>,
        extended: Collection<Extended>,
    ): List<Reference> =
        of(changed) +
            properties.flatMap { p -> p.backingField?.initializer?.let { of(it, p) }.orEmpty() } +
            classes.flatMap { of(it, it) } +
            extended.flatMap { x -> x.c.declarations.flatMap { startOf(it, x) } }

    /**
     * What a constructor runs, without the part of an [entered][Extended.entered] one that stays.
     */
    private fun startOf(d: IrDeclaration, x: Extended): List<Reference> =
        when (d) {
            is IrProperty -> d.backingField?.initializer?.let { of(it, d) }.orEmpty()
            is IrAnonymousInitializer -> of(d, d)
            is IrConstructor ->
                if (d in x.entered) partsOf(d, ofApp = false).flatMap { of(it, d) } else of(d, d)
            else -> emptyList()
        }

    /** The app calls the super constructor, then the update goes on. */
    private fun partsOf(c: IrConstructor, ofApp: Boolean) =
        c.body?.statements.orEmpty().filter { (it is IrDelegatingConstructorCall) == ofApp } +
            if (ofApp) c.parameters.mapNotNull { it.defaultValue } else emptyList()

    /** @param own the classes of the module */
    fun unchanged(
        items: Collection<Item>,
        own: Collection<IrClass>,
        extended: Map<IrClass, Extended>,
    ): List<Reference> =
        of(items.filter { it.owner.parentClassOrNull !in classes }) +
            own.filter { it !in classes }
                .flatMap { c ->
                    c.declarations.flatMap { d ->
                        when (d) {
                            // these have no check for an update
                            is IrConstructor ->
                                when {
                                    c !in extended -> of(d, d)
                                    d in extended.getValue(c).entered ->
                                        partsOf(d, ofApp = true).flatMap { of(it, d) }
                                    else -> emptyList()
                                }
                            is IrEnumEntry -> d.initializerExpression?.let { of(it, d) }.orEmpty()
                            else -> emptyList()
                        }
                    }
                }

    private inner class Finder(private val file: IrFile) : IrVisitorVoid() {
        val found = ArrayList<Reference>()
        private var isCompared = false

        private fun add(x: IrElement, d: IrDeclaration?) {
            val key =
                when (d) {
                    is IrFunction -> Keys.fn(d)
                    is IrProperty -> "prop " + Keys.prop(d)
                    else -> return
                }
            val name =
                if (d is IrConstructor) d.parentAsClass.name else (d as IrDeclarationWithName).name
            val line =
                if (x.startOffset < 0) "" else ":${file.fileEntry.getLineNumber(x.startOffset) + 1}"
            val place = file.fileEntry.name.substringAfterLast('/') + line
            found += Reference(key, name.asString(), place, isCompared)
        }

        private inline fun with(compared: Boolean, block: () -> Unit) {
            val before = isCompared
            isCompared = compared
            block()
            isCompared = before
        }

        private fun addShared(x: IrElement, at: IrDeclaration, compared: Boolean) {
            val all =
                shared[x]
                    ?: run {
                        shared[x] = emptyList() // it can call itself
                        of(x, at).distinct().also { shared[x] = it }
                    }
            found += if (compared) all.map { it.copy(isCompared = true) } else all
        }

        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitClass(declaration: IrClass) {
            // a class inside of a replaced one can still be that of the installed app
            if (declaration in classes || declaration.isInsideCode()) super.visitClass(declaration)
        }

        // what a lambda does is not what the function around it gets
        override fun visitFunctionExpression(expression: IrFunctionExpression) =
            with(compared = false) { super.visitFunctionExpression(expression) }

        override fun visitCallableReference(expression: IrCallableReference<*>) {
            // `by` has one, too, but only the delegate gets it
            if (expression.origin != IrStatementOrigin.PROPERTY_REFERENCE_FOR_DELEGATE)
                add(expression, expression.symbol.owner as? IrDeclaration)
            super.visitCallableReference(expression)
        }

        override fun visitRichFunctionReference(expression: IrRichFunctionReference) {
            val target = expression.reflectionTargetSymbol?.owner as? IrDeclaration
            if (target == null) return with(compared = false) { visitElement(expression) }
            if (!expression.type.isJava()) add(expression, target)
            expression.boundValues.forEach { it.acceptVoid(this) }
        }

        override fun visitRichPropertyReference(expression: IrRichPropertyReference) {
            if (expression.origin != IrStatementOrigin.PROPERTY_REFERENCE_FOR_DELEGATE)
                add(expression, expression.reflectionTargetSymbol?.owner as? IrDeclaration)
            super.visitRichPropertyReference(expression)
        }

        override fun visitTypeOperator(expression: IrTypeOperatorCall) {
            // `Runnable(this::onEvent)` is a new object each time, in a native build as well
            val isJava =
                expression.operator == IrTypeOperator.SAM_CONVERSION &&
                    expression.typeOperand.isJava()
            if (isJava) expression.argument.acceptChildrenVoid(this)
            else super.visitTypeOperator(expression)
        }

        override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
            val f = expression.symbol.owner
            val compared = isCompared || compares(expression)
            for ((i, p) in f.parameters.withIndex()) if (expression.arguments[i] == null)
                defaultOf(f, i)?.let { addShared(it, p.parent as? IrDeclaration ?: f, compared) }
            // what it returns can be the reference that the call around it gets
            if (f.isInline) f.body?.let { addShared(it, f, isCompared) }
            with(compared) { super.visitFunctionAccess(expression) }
        }
    }
}

private fun defaultOf(f: IrFunction, i: Int): IrElement? =
    (listOf(f) + (f as? IrSimpleFunction)?.allOverridden().orEmpty()).firstNotNullOfOrNull {
        it.parameters.getOrNull(i)?.defaultValue
    }

private fun IrType.isJava() =
    classOrNull?.owner?.origin == IrDeclarationOrigin.IR_EXTERNAL_JAVA_DECLARATION_STUB

/** Whether the function looks for an object that is equal to one of the arguments. */
private fun compares(call: IrFunctionAccessExpression): Boolean {
    val f = call.symbol.owner
    // a button with `onClick = ::close` can be called `CancelButton` or `removeButton`
    if (f.hasAnnotation(COMPOSABLE)) return false
    val name = f.name.asString()
    if (COMPARES.matches(name)) return true
    val owner = call.arguments.firstOrNull()?.type?.classOrNull?.owner ?: return false
    return name in OF_COLLECTIONS &&
        (listOf(owner) + owner.getAllSuperclasses()).any { it.kotlinFqName.asString() in WITH_KEYS }
}

private val COMPOSABLE = FqName("androidx.compose.runtime.Composable")

private val COMPARES =
    Regex(
        "(remove|unregister|unsubscribe|unlisten|unobserve|minus|contains|indexOf|lastIndexOf|equals|EQEQ).*|" +
            "(cancel|clear|delete|detach|disconnect|dispose|drop|off|stop|unbind)" +
            "(.*(Callback|Handler|Listener|Observer|Receiver|Subscriber|Watcher)s?)?"
    )

private val OF_COLLECTIONS =
    setOf(
        "add",
        "addAll",
        "compute",
        "computeIfAbsent",
        "computeIfPresent",
        "get",
        "getOrDefault",
        "getOrElse",
        "getOrPut",
        "getValue",
        "merge",
        "plus",
        "plusAssign",
        "put",
        "putAll",
        "putIfAbsent",
        "replace",
        "set",
    )

/** These find an entry by an equal one. */
private val WITH_KEYS = setOf("kotlin.collections.Map", "kotlin.collections.Set")

/**
 * What to say about references that are both [inUpdate] and in code that stays. The first list is
 * for those where something compares them, the second one for the rest.
 */
internal fun unequal(
    inUpdate: List<Reference>,
    unchanged: List<Reference>,
): Pair<List<String>, List<String>> {
    // two of them can be in one line
    fun merged(all: List<Reference>) =
        all.groupBy { it.key to it.place }
            .values
            .map { same -> same.firstOrNull { it.isCompared } ?: same.first() }
    val others = merged(unchanged).groupBy { it.key }
    val pairs =
        merged(inUpdate).mapNotNull { r ->
            val same = others[r.key] ?: return@mapNotNull null
            // one adds, the other one removes
            r to (same.firstOrNull { it.isCompared != r.isCompared } ?: same.first())
        }
    fun text(r: Reference, other: Reference) =
        "${r.place}: the reference to ${r.name} is not equal to the one at ${other.place}, which the update does not change"
    val (compared, rest) = pairs.partition { (r, other) -> r.isCompared || other.isCompared }
    return compared.map { (r, other) ->
        text(r, other) +
            ". If one place adds a listener and the other removes it, it stays registered. Change both functions in the same update"
    } to rest.map { (r, other) -> text(r, other) }
}
