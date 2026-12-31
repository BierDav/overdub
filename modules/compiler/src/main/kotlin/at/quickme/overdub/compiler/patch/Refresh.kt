@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.allOverridden
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.sha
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
 * @property call the call with the argument, null for another kind of site
 * @property moved the properties with the lambda around it and those in it, see [movedLambda]
 * @property uses the functions and values of the app behind it, except composable functions
 */
internal class Site(
    val name: Int,
    val cache: IrCall?,
    val call: ComposableCall?,
    val moved: Set<IrProperty>,
    val uses: Set<String>,
)

/**
 * The [Site]s of a composable function with these [calls]. If it has no group of its own, as in
 * `fun rememberTheme() = remember { Theme() }`, what it keeps belongs to its callers.
 */
internal fun sites(f: IrFunction, calls: List<ComposableCall>): List<Site> {
    val self = Keys.forAll(Keys.fn(f))
    val sites = ArrayList<Site>()
    val constants = IdentityHashMap<IrCall, ArrayList<ComposableCall>>()
    for (c in calls) constants.getOrPut(c.call) { ArrayList() }.add(c)
    val moved = HashSet<IrElement>()
    // inlined, or part of a value that Compose keeps
    val kept = HashSet<IrElement>()
    var within = emptySet<IrProperty>()
    var caches = 0
    var lambdas = 0
    f.acceptChildrenVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunctionExpression(expression: IrFunctionExpression) {
                // Kotlin/Native has one object for all calls, and Compose does not keep it
                if (!expression.function.isComposable() && expression !in kept)
                    add(nameOf("lambda ${lambdas++}"), listOf(expression))
                super.visitFunctionExpression(expression)
            }

            override fun visitCall(expression: IrCall) {
                val t = expression.symbol.owner
                if (t.isInline)
                    expression.arguments.filterIsInstance<IrFunctionExpression>().forEach(kept::add)
                for (call in constants[expression].orEmpty()) for ((name, values) in
                    call.constants) add(name, values, call = call)
                if (t.isCache()) {
                    val n = caches++
                    kept += lambdasIn(expression.arguments.last())
                    if (expression.keepsOnlyValue())
                        add(
                            nameOf("cache $n"),
                            listOfNotNull(expression.arguments.last()) +
                                expression.usedByCalculation(),
                            cache = expression,
                        )
                } else
                    t.movedLambda()?.takeIf(moved::add)?.let {
                        val before = within
                        within = t.movedProperties()
                        it.acceptVoid(this)
                        within = before
                    }
                super.visitCall(expression)
            }

            private fun nameOf(site: String) = "$self $site".hashCode()

            private fun add(
                name: Int,
                code: List<IrElement>,
                cache: IrCall? = null,
                call: ComposableCall? = null,
            ) {
                val uses = usesOf(code)
                sites += Site(name, cache, call, within + uses.moved, uses.names)
            }
        }
    )
    return sites
}

/**
 * What a property with content remembers as a value.
 *
 * @property moved see [Site.moved]
 * @property uses see [Site.uses]
 */
internal class Kept(val moved: Set<IrProperty>, val uses: Set<String>)

/** Null if [p] has no content that remembers a value. */
internal fun keptBy(p: IrProperty): Kept? {
    val getter = p.getter ?: return null
    val content = getter.movedLambda() ?: return null
    val moved = LinkedHashSet(getter.movedProperties())
    val uses = LinkedHashSet<String>()
    val seen = HashSet<IrElement>()
    content.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitCall(expression: IrCall) {
                val t = expression.symbol.owner
                // A lambda or a derived state can still run the new code.
                if (t.isCache() && expression.type.isValue() && expression.keepsOnlyValue())
                    uses +=
                        usesOf(
                                listOfNotNull(expression.arguments.last()) +
                                    expression.usedByCalculation()
                            )
                            .names
                t.movedLambda()?.takeIf(seen::add)?.let {
                    moved += t.movedProperties()
                    it.acceptVoid(this)
                }
                super.visitCall(expression)
            }
        }
    )
    return if (uses.isEmpty()) null else Kept(moved, uses)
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
internal fun IrCall.keepsOnlyValue(): Boolean {
    val body = (arguments.last() as? IrFunctionExpression)?.function?.body ?: return false
    val code = body.statements
    val made = code.lastOrNull().let { if (it is IrReturn) it.value else it as? IrExpression }
    // more code around it can hold state for it
    val isAlone = code.size == 1
    return when {
        made == null -> false
        type.isFunction() || type.isSuspendFunction() ->
            isAlone && (made is IrFunctionExpression || (made as? IrFunctionReference).isPlain())
        type.classOrNull?.owner?.kotlinFqName?.asString() == "androidx.compose.runtime.State" ->
            isAlone &&
                (made as? IrCall)?.symbol?.owner?.kotlinFqName?.asString() ==
                    "androidx.compose.runtime.derivedStateOf"
        else -> type.isValue() && made.type.isValue()
    }
}

/** `Counter()::next` has an object of its own. */
private fun IrFunctionReference?.isPlain() =
    this != null && arguments.all { it == null || it is IrGetValue }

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

/** The functions and values of the app behind some code, and the moved lambdas in it. */
private class Uses {
    val names = LinkedHashSet<String>()
    val moved = LinkedHashSet<IrProperty>()
}

/** What the code in [roots] uses, also through local functions, classes and lambdas. */
private fun usesOf(roots: List<IrElement>): Uses {
    val uses = Uses()
    val seen = HashSet<Pair<IrElement, Boolean>>()
    val open = ArrayDeque<Pair<IrElement, Boolean>>()
    /**
     * Composable code runs again on its own. But the rows of a list have a composition of their
     * own, and only another builder, the plain lambda around them, brings new ones.
     */
    var isInLambda = false
    fun more(e: IrElement) {
        if (seen.add(e to isInLambda)) open.add(e to isInLambda)
    }
    val visitor =
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunctionExpression(expression: IrFunctionExpression) {
                val before = isInLambda
                if (!expression.function.isComposable()) isInLambda = true
                if (isInLambda) super.visitFunctionExpression(expression)
                isInLambda = before
            }

            override fun visitGetField(expression: IrGetField) {
                uses.names.add("init:" + Keys.fld(expression.symbol.owner))
                super.visitGetField(expression)
            }

            override fun visitMemberAccess(expression: IrMemberAccessExpression<*>) {
                when (val owner = expression.symbol.owner) {
                    is IrSimpleFunction ->
                        if (owner.isLocal) more(owner)
                        else {
                            owner.movedLambda()?.let {
                                if (isInLambda) uses.moved += owner.movedProperties()
                                more(it)
                            }
                            // one with a group of its own counts for nothing, see reached
                            if (isInLambda || !owner.isComposable())
                                uses.names.add("fn:" + Keys.fn(owner))
                        }
                    is IrConstructor ->
                        if (owner.parentAsClass.isInsideCode()) more(owner.parentAsClass)
                        else uses.names.add("fn:" + Keys.fn(owner))
                }
                if (expression is IrFunctionAccessExpression) defaults(expression)
                super.visitMemberAccess(expression)
            }

            /** Default values of arguments that a call leaves out. They belong to the caller. */
            private fun defaults(call: IrFunctionAccessExpression) {
                val f = call.symbol.owner
                if (f.isComposable()) return
                val all = listOf(f) + (f as? IrSimpleFunction)?.allOverridden().orEmpty()
                for (n in f.parameters.indices) if (call.arguments.getOrNull(n) == null) {
                    val owner = all.firstOrNull { it.parameters.getOrNull(n)?.defaultValue != null }
                    owner?.parameters[n]?.defaultValue?.expression?.let(::more)
                    // in another module
                    if (owner != null) uses.names.add("default:${Keys.fn(owner)}#$n")
                }
            }
        }
    roots.forEach(::more)
    while (open.isNotEmpty()) {
        val (e, inLambda) = open.removeFirst()
        isInLambda = inLambda
        e.acceptVoid(visitor)
    }
    return uses
}

/** The property with a [movedLambda], and the one in the source that keeps it. */
private fun IrSimpleFunction.movedProperties(): Set<IrProperty> {
    val own = correspondingPropertySymbol!!.owner
    val getter = (own.backingField?.initializer?.expression as? IrCall)?.symbol?.owner
    val inner = getter?.takeIf { it.parentClassOrNull?.holdsMovedLambdas() == true }
    return setOfNotNull(own, inner?.correspondingPropertySymbol?.owner)
}

/**
 * Lets the running app make single [Site]s again after a change behind them. The function around
 * one has to be in the update for that, also if it did not change itself.
 *
 * A site that was prepared once stays prepared for as long as the same app is [installed]: only
 * then can undoing the change bring the old value back. [file] remembers them.
 *
 * It also remembers the [Slots.layout] of functions without a group while they are as in the
 * installed app. A direct edit of one can only make its values again if they stay in their places.
 */
internal class Refresh(
    private val file: File?,
    private val installed: Manifest,
    private val context: IrPluginContext,
    private val text: (IrElement) -> String,
) {
    private val slots = IdentityHashMap<IrFunction, Pair<Slots?, List<Site>>>()
    private val conditions = IdentityHashMap<IrCall, IrExpression>()

    /**
     * The constants that tell of a prepared site: in the condition of a value, or the flags of a
     * call. With their names for `overdubFlags`.
     */
    val flags = IdentityHashMap<IrConst, Int>()

    /** Properties whose lambda has to come from the update. */
    val moved = HashSet<IrProperty>()
    private val prepared = HashSet<Int>()
    private val layouts = HashMap<String, String>()
    private val ownLayouts = HashMap<String, String>()

    /** They would need a property that cannot get a new value. */
    private val stuckSites = HashSet<Int>()

    /** Functions that have to run from the update because of their own sites. */
    private val needed = HashSet<String>()

    /** And those that keep something for a function without a group, see [ReloadItem.callers]. */
    private var calling = emptySet<String>()

    /** Functions that are in the update only for that. */
    private var added = emptySet<Item>()

    /** The linker would not find everything that these use. */
    private val stuck = HashSet<String>()

    /** Everything that is the same as in the installed app, before this class changed any code. */
    private var same: Set<String>? = null

    /** The first look at the code counts: [prepare] changes it. */
    fun slotsOf(i: Item): Pair<Slots?, List<Site>> =
        slots.getOrPut(i.fn!!) {
            val all = slotsWithin(i.fn, installed.slots[i.key]?.calls.orEmpty(), text)
            val sites = if (all == null || i.fn.isInline) emptyList() else sites(i.fn, all.calls)
            // What had no group in the installed app keeps going with its callers, also if an edit
            // brings groups into it, such as those of an `if`.
            val isInCaller = all != null && (all.keys.isEmpty() || i.key !in installed.slots)
            if (isInCaller && !i.fn.isInline) ownLayouts[i.key] = sha(all.layout)
            all?.takeIf { it.keys.isNotEmpty() } to sites
        }

    fun isPrepared(s: Site) = s.name in prepared

    /** See [ReloadItem.layout]. One that had groups in the installed app has another one now. */
    fun layoutOf(i: Item): String? {
        val now = ownLayouts[i.key] ?: return null
        val old = layouts[i.key] ?: if (i.key in installed.slots) "" else return null
        return if (now == old) "" else now
    }

    fun canPrepare(i: Item, s: Site) = s.name !in stuckSites && canPrepare(i)

    /** Whether the update can contain the function around a site. */
    fun canPrepare(i: Item) =
        i.why == null &&
            i.key !in stuck &&
            (installed.functions[i.key]?.first ?: -1) >= 0 &&
            !anon(i.fn!!.returnType)

    /**
     * Prepares what the changes in the [graph] reach, once for every build.
     *
     * @param fits whether these properties can get a new value without a refusal
     * @return whether that changed any code, so that it has to be translated again
     */
    fun prepare(
        items: List<Item>,
        changed: Set<Item>,
        fits: (Set<IrProperty>) -> Boolean,
        graph: () -> List<ReloadItem>,
    ): Boolean {
        if (same != null) return false
        same = items.filter { it !in changed }.mapTo(HashSet()) { it.key }
        val sites =
            items.filter { it.fn != null }.flatMap { i -> slotsOf(i).second.map { i to it } }
        val before = read()
        val known = layouts.size
        for ((key, layout) in ownLayouts) if (key in same.orEmpty()) layouts[key] = layout
        val all = graph()
        val reached = ReloadItem.reached(all)
        for ((i, s) in sites) if (
            (s.name in before ||
                i in changed && layoutOf(i) != null ||
                s.uses.any { Keys.forAll(it) in reached }) && canPrepare(i)
        ) {
            if (s.moved.isNotEmpty() && !fits(s.moved)) {
                stuckSites += s.name
                continue
            }
            prepared += s.name
            needed += i.key
            moved += s.moved
            s.cache?.let { watch(i.fn!!, it) }
            s.call?.let { call -> call.flags?.let { flags[it] = call.name } }
        }
        calling = callers(items, if (prepared.isEmpty()) all else graph())
        // A partial comparison does not see the others.
        if (!before.containsAll(prepared) || layouts.size != known) write(before + prepared)
        return prepared.isNotEmpty()
    }

    private fun callers(items: List<Item>, graph: List<ReloadItem>): Set<String> {
        // the first name is its own, the others are those of what it overrides
        val names = ReloadItem.callers(graph).mapTo(HashSet()) { it.names.first() }
        return items
            .filter { it.fn != null && Keys.forAll("fn:" + Keys.fn(it.fn)) in names }
            .filter(::canPrepare)
            .mapTo(HashSet()) { it.key }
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
        // two functions can show the same content
        conditions.putIfAbsent(cache, condition)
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
        changed.removeAll { it.key in same }
        val some = items.filter { (it.key in needed || it.key in calling) && it.key in same }
        added = some.toSet()
        return some
    }

    /**
     * The update cannot contain [some] because of their sites, so they keep what they have. Then
     * others do not have to run again for them either.
     *
     * @return what is in the update only because of sites
     */
    fun leaveStale(some: List<Item>, graph: () -> List<ReloadItem>): Set<Item> {
        if (some.isEmpty()) return added
        some.mapTo(stuck) { it.key }
        val calling = callers(added.toList(), graph())
        added =
            added.filterTo(LinkedHashSet()) {
                it.key !in stuck && (it.key in needed || it.key in calling)
            }
        return added
    }

    fun isOnlyRefreshed(i: Item) = i in added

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
        for (line in lines) if ('\t' in line)
            layouts[line.substringAfter('\t')] = line.substringBefore('\t')
        return lines.drop(1).mapNotNullTo(HashSet()) { it.toIntOrNull() }
    }

    private fun write(names: Set<Int>) {
        val file = file ?: return
        file.absoluteFile.parentFile.mkdirs()
        val places = layouts.toSortedMap().map { (key, layout) -> "$layout\t$key" }
        file.writeText((listOf(installed.hostId) + names.sorted() + places).joinToString("\n"))
    }

    private companion object {
        /** Compose's flags for an argument that is always the same, see `overdubFlags`. */
        const val NEVER_CHANGES = 6
    }
}
