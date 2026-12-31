@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.parts.Manifest
import java.io.File
import java.util.IdentityHashMap
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * A remembered value, a lambda or an argument that Compose keeps although a function behind it
 * changed. It can be made again without losing what the user did.
 *
 * @property name what the running app calls it. The same in every version as long as the function
 *   keeps its [Slots.shape].
 * @property cache Compose's call that keeps the value. Null if it is enough to run the function
 *   again from the update.
 * @property moved the property with the lambda around it, see [movedLambda]
 * @property uses the functions and values of the app behind it, except composable functions
 */
internal class Site(
    val name: Int,
    val cache: IrCall?,
    val moved: IrProperty?,
    val uses: Set<String>,
)

/** The [Site]s of a composable function with the groups and calls in [own]. */
internal fun sites(f: IrFunction, own: Slots): List<Site> {
    val self = Keys.forAll(Keys.fn(f))
    val sites = ArrayList<Site>()
    val constants = IdentityHashMap<IrCall, ArrayList<ComposableCall>>()
    for (c in own.calls) constants.getOrPut(c.call) { ArrayList() }.add(c)
    val moved = HashSet<IrElement>()
    // inlined, or part of a value that Compose keeps
    val kept = HashSet<IrElement>()
    var within: IrProperty? = null
    var caches = 0
    var lambdas = 0
    f.acceptChildrenVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunctionExpression(expression: IrFunctionExpression) {
                // Kotlin/Native has one object for all calls, and Compose does not keep it
                if (!expression.function.isComposable() && expression !in kept)
                    add("lambda ${lambdas++}", null, listOf(expression))
                super.visitFunctionExpression(expression)
            }

            override fun visitCall(expression: IrCall) {
                val t = expression.symbol.owner
                if (t.isInline)
                    expression.arguments.filterIsInstance<IrFunctionExpression>().forEach(kept::add)
                for (call in constants[expression].orEmpty()) for ((name, values) in
                    call.constants) sites += Site(name, null, within, usesOf(values))
                if (t.isCache()) {
                    val n = caches++
                    kept += lambdasIn(expression.arguments.last())
                    if (expression.keepsOnlyValue())
                        add(
                            "cache $n",
                            expression,
                            listOfNotNull(expression.arguments.last()) +
                                expression.usedByCalculation(),
                        )
                } else
                    t.movedLambda()?.takeIf(moved::add)?.let {
                        val before = within
                        within = t.correspondingPropertySymbol!!.owner
                        it.acceptVoid(this)
                        within = before
                    }
                super.visitCall(expression)
            }

            private fun add(name: String, cache: IrCall?, code: List<IrElement>) {
                sites += Site("$self $name".hashCode(), cache, within, usesOf(code))
            }
        }
    )
    return sites
}

private fun lambdasIn(code: IrElement?): List<IrFunctionExpression> = buildList {
    code?.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunctionExpression(expression: IrFunctionExpression) {
                add(expression)
                super.visitFunctionExpression(expression)
            }
        }
    )
}

/**
 * Whether what this `cache` call keeps is only a value, so that nobody misses the old one. In doubt
 * it is not: an old value is better than lost state.
 */
private fun IrCall.keepsOnlyValue(): Boolean {
    val body = (arguments.last() as? IrFunctionExpression)?.function?.body ?: return false
    val code = body.statements
    val made = code.lastOrNull().let { if (it is IrReturn) it.value else it as? IrExpression }
    return when {
        made == null -> false
        type.isFunction() || type.isSuspendFunction() ->
            // more code around the lambda can hold state for it
            code.size == 1 && (made is IrFunctionExpression || made is IrFunctionReference)
        type.classOrNull?.owner?.kotlinFqName?.asString() == "androidx.compose.runtime.State" ->
            (made as? IrCall)?.symbol?.owner?.kotlinFqName?.asString() ==
                "androidx.compose.runtime.derivedStateOf"
        else -> type.isValue() && made.type.isValue()
    }
}

private val COLLECTIONS = listOf("List", "Set", "Map").map { "kotlin.collections.$it" }

private fun IrType.isValue(): Boolean {
    val c = classOrNull?.owner ?: return false
    val name = c.kotlinFqName.asString()
    return when {
        makeNotNull().isPrimitiveType() || name == "kotlin.String" -> true
        c.kind == ClassKind.ENUM_CLASS -> true
        c.isValue -> c.primaryConstructor?.parameters?.singleOrNull()?.type?.isValue() == true
        name in COLLECTIONS || c.annotations.any { it.isImmutable() } ->
            (this as IrSimpleType).arguments.all { it.typeOrNull?.isValue() == true }
        else -> false
    }
}

private fun IrConstructorCall.isImmutable() =
    symbol.owner.parentAsClass.kotlinFqName.asString() == "androidx.compose.runtime.Immutable"

/** What the code in [roots] uses of the app, also through local functions, classes and lambdas. */
private fun usesOf(roots: List<IrElement>): Set<String> {
    val names = LinkedHashSet<String>()
    val seen = HashSet(roots)
    val open = ArrayDeque(roots)
    fun more(e: IrElement) {
        if (seen.add(e)) open.add(e)
    }
    val visitor =
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunctionExpression(expression: IrFunctionExpression) {
                // it runs again on its own
                if (!expression.function.isComposable()) super.visitFunctionExpression(expression)
            }

            override fun visitGetField(expression: IrGetField) {
                names.add("init:" + Keys.fld(expression.symbol.owner))
                super.visitGetField(expression)
            }

            override fun visitMemberAccess(expression: IrMemberAccessExpression<*>) {
                when (val owner = expression.symbol.owner) {
                    is IrSimpleFunction ->
                        if (owner.isLocal) more(owner)
                        else if (!owner.isComposable()) {
                            owner.movedLambda()?.let(::more)
                            names.add("fn:" + Keys.fn(owner))
                        }
                    is IrConstructor ->
                        if (owner.parentAsClass.isInsideCode()) more(owner.parentAsClass)
                        else names.add("fn:" + Keys.fn(owner))
                }
                super.visitMemberAccess(expression)
            }
        }
    while (open.isNotEmpty()) open.removeFirst().acceptVoid(visitor)
    return names
}

/**
 * Lets the running app make single [Site]s again after a change behind them. The function around
 * one has to be in the update for that, also if it did not change itself.
 *
 * A site that was prepared once stays prepared for as long as the same app is [installed]: only
 * then can undoing the change bring the old value back. [file] remembers them.
 */
internal class Refresh(
    private val file: File?,
    private val installed: Manifest,
    private val context: IrPluginContext,
    private val text: (IrElement) -> String,
) {
    private val slots = IdentityHashMap<IrFunction, Pair<Slots?, List<Site>>>()
    private val conditions = IdentityHashMap<IrCall, IrExpression>()

    /** The constant in the condition of a prepared value, and its name for `overdubFlags`. */
    val flags = IdentityHashMap<IrConst, Int>()

    /** Properties whose lambda has to come from the update. */
    val moved = HashSet<IrProperty>()
    private val prepared = HashSet<Int>()

    /** Functions that have to run from the update. */
    private val needed = HashSet<String>()

    /** The linker would not find everything that these use. */
    private val stuck = HashSet<String>()

    /** Everything that is the same as in the installed app, before this class changed any code. */
    private var same: Set<String>? = null

    /** The first look at the code counts: [prepare] changes it. */
    fun slotsOf(i: Item): Pair<Slots?, List<Site>> =
        slots.getOrPut(i.fn!!) {
            val own = slots(i.fn, installed.slots[i.key]?.calls.orEmpty(), text)
            own to if (own == null || i.fn.isInline) emptyList() else sites(i.fn, own)
        }

    fun isPrepared(s: Site) = s.name in prepared

    /** Whether the update can contain the function around a site. */
    fun canPrepare(i: Item) =
        i.why == null &&
            i.key !in stuck &&
            (installed.functions[i.key]?.first ?: -1) >= 0 &&
            !anon(i.fn!!.returnType)

    /**
     * Prepares what [others] and the changes in [items] reach, once for every build.
     *
     * @return whether that changed any code, so that it has to be translated again
     */
    fun prepare(
        items: List<Item>,
        changed: Set<Item>,
        graph: () -> List<ReloadItem>,
    ): Boolean {
        if (same != null) return false
        same = items.filter { it !in changed }.mapTo(HashSet()) { it.key }
        val sites =
            items.filter { it.fn != null }.flatMap { i -> slotsOf(i).second.map { i to it } }
        if (sites.isEmpty()) return false
        val before = read()
        val reached = ReloadItem.reached(graph())
        if (before.isEmpty() && reached.isEmpty()) return false
        for ((i, s) in sites) if (
            (s.name in before || s.uses.any { Keys.forAll(it) in reached }) && canPrepare(i)
        ) {
            prepared += s.name
            if (s.moved != null) moved += s.moved else needed += i.key
            s.cache?.let { watch(i.fn!!, it) }
        }
        // A partial comparison does not see the others.
        if (!before.containsAll(prepared)) write(before + prepared)
        return prepared.isNotEmpty()
    }

    /** `cache(changed(key)) { … }` becomes `cache(changed(key) or (6 < 6)) { … }`. */
    private fun watch(f: IrFunction, cache: IrCall) {
        val condition = cache.arguments[1] ?: return
        val builtIns = context.irBuiltIns
        val int = builtIns.intClass
        val or = builtIns.booleanClass.functions.single { it.owner.name.asString() == "or" }
        DeclarationIrBuilder(context, f.symbol, cache.startOffset, cache.endOffset).run {
            // The runtime clears a bit of it while it refreshes, as in the flags of an argument.
            val flag = irInt(NEVER_CHANGES)
            flags[flag] = nameOf(cache, f) - 1
            val isFresh = irCall(builtIns.lessFunByOperandType.getValue(int))
            isFresh.arguments[0] = flag
            isFresh.arguments[1] = irInt(NEVER_CHANGES)
            val either = irCall(or)
            either.arguments[0] = condition
            either.arguments[1] = isFresh
            cache.arguments[1] = either
        }
        conditions[cache] = condition
    }

    private fun nameOf(cache: IrCall, f: IrFunction) =
        slots.getValue(f).second.single { it.cache === cache }.name

    /**
     * After the code is made: the functions that are in the update only because of their sites.
     * From here on they look like in the source again, for everything that compares the app.
     */
    fun finish(items: List<Item>, changed: MutableList<Item>): List<Item> {
        for ((cache, condition) in conditions) cache.arguments[1] = condition
        val same = same.orEmpty()
        val different = changed.filter { it.key in same }
        changed.removeAll(different.toSet())
        return (different + items.filter { it.key in needed && it.key in same }).distinct().filter {
            it.fn != null && canPrepare(it)
        }
    }

    /** The update does not contain [i] because of its sites, so they keep what they have. */
    fun leaveStale(i: Item) {
        stuck += i.key
    }

    /**
     * The hash that the code has without what this class added, for [items] that did not change.
     */
    fun forget(items: List<Item>) {
        for (i in items) if (i.key in same.orEmpty())
            installed.functions[i.key]?.let { i.hash = it.second }
    }

    private fun read(): Set<Int> {
        val lines = file?.takeIf { it.isFile }?.readLines().orEmpty()
        if (lines.firstOrNull() != installed.hostId) return emptySet()
        return lines.drop(1).mapNotNullTo(HashSet()) { it.toIntOrNull() }
    }

    private fun write(names: Set<Int>) {
        val file = file ?: return
        file.absoluteFile.parentFile.mkdirs()
        file.writeText((listOf(installed.hostId) + names.sorted()).joinToString("\n"))
    }

    private companion object {
        /** Compose's flags for an argument that is always the same, see `overdubFlags`. */
        const val NEVER_CHANGES = 6
    }
}
