package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Extended
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.constructorKey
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
 * @param isOwn whether no other module can have a reference to the same
 */
internal data class Reference(
    val key: String,
    val name: String,
    val place: String,
    val isCompared: Boolean,
    val isOwn: Boolean,
)

/**
 * Finds the references that are both in the update and in code that it does not change.
 *
 * @param classes those that exist only in the update
 * @param isInModule whether the module declares it
 * @param isApp whether no other module uses this one
 */
internal class References(
    private val classes: Set<IrClass>,
    private val isInModule: (IrDeclaration) -> Boolean,
    private val isApp: Boolean,
) {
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

    /**
     * The app calls the super constructor, then the update goes on. Default values belong to the
     * callers, also those of other constructors.
     */
    private fun partsOf(c: IrConstructor, ofApp: Boolean) =
        c.body?.statements.orEmpty().filter { (it is IrDelegatingConstructorCall) == ofApp }

    /**
     * The unchanged functions that have to run from the update as well, because something looks for
     * an equal reference. They can have more references, so the functions with those have to come,
     * too. If one of all these references can also be made where an update has no part, nothing
     * comes along for it: something that works would find no equal one any more.
     *
     * @param stuck those in code that has to stay
     * @param open the functions, without initializers, that can come along
     * @param able whether these can come along together
     */
    fun partners(
        inUpdate: List<Reference>,
        stuck: List<Reference>,
        open: Collection<Item>,
        able: (Set<Item>) -> Boolean,
    ): Set<Item> {
        val start = inUpdate.mapTo(LinkedHashSet()) { it.key }
        if (start.isEmpty()) return emptySet()
        val inOpen =
            open.filter { it.owner.parentClassOrNull !in classes }.associateWith { of(listOf(it)) }
        val makers = HashMap<String, MutableList<Item>>()
        for ((i, all) in inOpen) for (x in all) makers.getOrPut(x.key) { ArrayList() }.add(i)
        val all = inUpdate + stuck + inOpen.values.flatten()
        val compared = all.filter { it.isCompared }.mapTo(HashSet()) { it.key }
        val outside = (stuck + all.filter { !it.isOwn }).mapTo(HashSet()) { it.key }

        fun group(key: String): Set<Item>? {
            val group = LinkedHashSet<Item>()
            val seen = hashSetOf(key)
            val next = ArrayDeque(seen)
            while (next.isNotEmpty()) {
                val k = next.removeLast()
                if (k in outside) return null
                // A comparison that has worked can be in a function with any name.
                for (i in makers[k].orEmpty()) if (group.add(i))
                    for (x in inOpen.getValue(i)) if (seen.add(x.key)) next.addLast(x.key)
            }
            return group.takeIf { it.isNotEmpty() && able(it) }
        }
        return start.filter { it in compared }.flatMapTo(LinkedHashSet()) { group(it).orEmpty() }
    }

    /**
     * @param own the classes of the module
     * @param functions those that the installed app has, changed or not
     */
    fun unchanged(
        items: Collection<Item>,
        functions: Collection<IrFunction>,
        own: Collection<IrClass>,
        extended: Map<IrClass, Extended>,
    ): List<Reference> =
        of(items.filter { it.owner.parentClassOrNull !in classes }) +
            functions
                .filter { it.parentClassOrNull !in classes }
                .flatMap { f -> forOthers(f).flatMap { of(it, f) } } +
            own.filter { it !in classes }
                .flatMap { c ->
                    c.declarations.flatMap { d ->
                        when (d) {
                            // these have no check for an update
                            is IrConstructor ->
                                forOthers(d).flatMap { of(it, d) } +
                                    when {
                                        c !in extended -> d.body?.let { of(it, d) }.orEmpty()
                                        d in extended.getValue(c).entered ->
                                            partsOf(d, ofApp = true).flatMap { of(it, d) }
                                        else -> emptyList()
                                    }
                            is IrSimpleFunction ->
                                if (d.body != null || d.isFakeOverride) emptyList()
                                else forOthers(d).flatMap { of(it, d) }
                            is IrEnumEntry -> d.initializerExpression?.let { of(it, d) }.orEmpty()
                            else -> emptyList()
                        }
                    }
                }

    /**
     * The default values for callers that the build does not see: other modules, Java code and
     * reflection. Each caller in this module has its own.
     */
    private fun forOthers(f: IrFunction): List<IrElement> {
        val all = f.parameters.mapNotNull { it.defaultValue }
        val isVisible =
            !isOwn(f) ||
                f.hasAnnotation(OVERLOADS) ||
                f is IrConstructor && all.size == f.parameters.size
        return if (isVisible) all else emptyList()
    }

    /** Whether no other module can make a reference to it. */
    private fun isOwn(d: IrDeclaration) =
        isInModule(d) &&
            (isApp ||
                generateSequence(d) { it.parentClassOrNull }
                    .any {
                        it is IrDeclarationWithVisibility &&
                            !it.visibility.isPublicAPI &&
                            !it.hasAnnotation(PUBLISHED)
                    })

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
            add(x, key, name.asString(), isOwn(d))
        }

        private fun add(x: IrElement, key: String, name: String, isOwn: Boolean) {
            val line =
                if (x.startOffset < 0) "" else ":${file.fileEntry.getLineNumber(x.startOffset) + 1}"
            val place = file.fileEntry.name.substringAfterLast('/') + line
            found += Reference(key, name, place, isCompared, isOwn)
        }

        /** @return whether it is the constructor of a fun interface, see [constructorKey] */
        private fun addConstructor(
            x: IrElement,
            origin: IrStatementOrigin?,
            made: IrFunction,
        ): Boolean {
            val key = constructorKey(origin, made) ?: return false
            val type = checkNotNull(made.returnType.classOrNull).owner
            add(x, key, type.name.asString(), isOwn(type))
            return true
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
            val made = (expression as? IrFunctionReference)?.symbol?.owner
            if (
                expression.origin != IrStatementOrigin.PROPERTY_REFERENCE_FOR_DELEGATE &&
                    (made == null || !addConstructor(expression, expression.origin, made))
            ) {
                // Kotlin 2.4 puts a local function around an adapted one
                val target = (expression as? IrFunctionReference)?.reflectionTarget
                add(expression, (target ?: expression.symbol).owner as? IrDeclaration)
            }
            super.visitCallableReference(expression)
        }

        override fun visitBlock(expression: IrBlock) {
            val reference = expression.withoutAdapter()
            if (reference === expression) return super.visitBlock(expression)
            // the default values that the adapter fills in, as in [visitRichFunctionReference]
            with(compared = false) { visitAdapter(expression) }
            reference.acceptVoid(this)
        }

        private fun visitAdapter(block: IrBlock) =
            block.statements.dropLast(1).forEach { it.acceptVoid(this) }

        override fun visitRichFunctionReference(expression: IrRichFunctionReference) {
            val isMade = addConstructor(expression, expression.origin, expression.invokeFunction)
            val target = expression.reflectionTargetSymbol?.owner as? IrDeclaration
            if (isMade || target == null) return with(compared = false) { visitElement(expression) }
            if (!expression.type.isJava()) add(expression, target)
            expression.boundValues.forEach { it.acceptVoid(this) }
            // the default values that `::Screen` fills in as a `() -> Screen`
            with(compared = false) { expression.invokeFunction.body?.acceptVoid(this) }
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
            if (!isJava) return super.visitTypeOperator(expression)
            val reference = expression.argument.withoutAdapter()
            // the adapter can still fill in a default value with a reference
            if (reference !== expression.argument) visitAdapter(expression.argument as IrBlock)
            reference.acceptChildrenVoid(this)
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

/** Kotlin 2.4 has a block with the local function around an adapted reference and the reference. */
private fun IrExpression.withoutAdapter(): IrExpression =
    (this as? IrBlock)
        ?.takeIf { it.origin == IrStatementOrigin.ADAPTED_FUNCTION_REFERENCE }
        ?.statements
        ?.lastOrNull() as? IrExpression ?: this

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
    val owner = call.arguments.firstOrNull()?.type?.classOrNull?.owner
    if (name in OF_COLLECTIONS && owner != null) {
        val all = listOf(owner) + owner.getAllSuperclasses()
        if (all.any { it.kotlinFqName.asString() in WITH_KEYS }) return true
    }
    // `removeAll(Item::isDone)` asks the function and does not look for it
    val library = f.getPackageFragment().packageFqName.asString().substringBefore('.')
    if (library in LIBRARIES && f.parameters.any { it.type.isCode() }) return false
    return COMPARES.matches(name)
}

private fun IrType.isCode() =
    isFunctionOrKFunction() ||
        classOrNull?.owner?.kotlinFqName?.asString().orEmpty().startsWith("java.util.function.")

private val LIBRARIES = setOf("kotlin", "java")
private val OVERLOADS = FqName("kotlin.jvm.JvmOverloads")
private val PUBLISHED = FqName("kotlin.PublishedApi")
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
