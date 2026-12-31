@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Callee
import at.quickme.overdub.compiler.codegen.Ext
import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.allOverridden
import at.quickme.overdub.compiler.codegen.constant
import at.quickme.overdub.compiler.codegen.isDefaultAccessor
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.many
import at.quickme.overdub.compiler.parts.text
import at.quickme.overdub.compiler.parts.textOrNull
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.IdentityHashMap
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * What Compose keeps for a composable function from one call to the next: its groups and the
 * remembered values in them, in order. As long as [shape] stays the same, a new version of the
 * function can continue with the state of the old one.
 *
 * @property keys the keys of the groups, first that of the function itself
 */
internal class Slots(
    val keys: List<IrConst>,
    val shape: String,
    val calls: List<ComposableCall>,
    /** Flags of an argument that became a constant only after Compose had looked at it. */
    val folded: List<IrConst>,
    /** As [shape], but without the code of values that can be made again, see [Site]. */
    val layout: String,
) {
    val arguments
        get() = calls.flatMap { it.arguments.entries }.associate { it.key to it.value }
}

/**
 * A call for which Compose knows at compile time that some arguments never change. That is not true
 * for an update, so the runtime has to find the calls with other arguments.
 *
 * @property flags the constant that tells the called function which arguments never change, or null
 *   if all of them can
 * @property name the called function, which of its calls this is, and which of its flags
 * @property arguments a hash of the source code of every such argument, by [name] plus its first
 *   bit in the flags, and by [name] alone which arguments these are
 * @property constants the code of these arguments, by [name] plus the bit
 */
internal class ComposableCall(
    val call: IrCall,
    val flags: IrConst?,
    val name: Int,
    val arguments: Map<Int, Int>,
    val constants: Map<Int, List<IrExpression>>,
)

/** The [Slots] that the installed app has, from its manifest. */
internal class InstalledSlots(val keys: List<Int>, val shape: String, val calls: Map<Int, Int>)

/** Null if [f] has no group of its own and thus belongs to that of its caller. */
internal fun slots(
    f: IrFunction,
    installed: Map<Int, Int> = emptyMap(),
    text: (IrElement) -> String,
): Slots? = slotsWithin(f, installed, text)?.takeIf { it.keys.isNotEmpty() }

/** The same also without a group, then with no [Slots.keys]. Null if [f] is not composable. */
internal fun slotsWithin(
    f: IrFunction,
    installed: Map<Int, Int>,
    text: (IrElement) -> String,
): Slots? {
    if (!f.isComposable()) return null
    val keys = ArrayList<IrConst>()
    val calls = ArrayList<ComposableCall>()
    val foldedFlags = ArrayList<IrConst>()
    val count = HashMap<String, Int>()
    val self = Keys.forAll(Keys.fn(f))
    val shape = StringBuilder()
    val layout = StringBuilder()
    fun keeps(what: String) {
        shape.append(what)
        layout.append(what)
    }
    val moved = HashSet<IrElement>()
    /** The source of an argument, also of a lambda that Compose has moved into an object. */
    fun source(e: IrExpression): String =
        text(e) + ((e as? IrCall)?.symbol?.owner?.movedLambda()?.let(text) ?: "")
    fun composable(e: IrCall) {
        val t = e.symbol.owner
        val callee = Keys.fn(t)
        val n = count.merge(callee, 1, Int::plus)
        val flags = ArrayList<IrConst?>()
        val sources = ArrayList<String>()
        val values = ArrayList<IrExpression?>()
        for ((p, a) in t.parameters.zip(e.arguments)) {
            val name = p.name.asString()
            if (name.startsWith("\$changed")) {
                flags.add(a?.staticFlags())
                // A computed argument can take a comparison slot before the first remember.
                // Forwarded arguments get their flags from the caller, so keep the whole mask.
                if (a != null && a !is IrConst) keeps("flags $callee $n $name " + text(a))
            } else if (name.startsWith("\$default")) {
                if (a is IrConst && a.value != 0) keeps("default $callee $n $name ${a.value}")
            } else if (name != "\$composer") {
                sources.add(a?.let(::source).orEmpty())
                values.add(a)
            }
            // UIKitView, AndroidView and the like call this once and keep the view
            if (name == "factory" && a != null) keeps("f" + source(a))
        }
        // Compose has its own place for receivers, so there all arguments count as one
        val single = t.parameters.all { it.kind == IrParameterKind.Regular }
        for ((i, original) in flags.withIndex()) {
            // the space at the end leaves room for the bits between two names
            val call = "$self $callee $n $i ".hashCode()
            val folded =
                if (call + 1 in installed) e.foldedStringFlags(single, i, sources.size) else null
            val flag = folded ?: original
            folded?.let(foldedFlags::add)
            val static = if (folded != null) listOf(1) else flag?.let(::staticBits).orEmpty()
            // A call with only constants needs no comparison slots. Adding or removing one
            // should leave the other remembered values alone.
            val size = (sources.size - i * 10).coerceIn(0, 10)
            if (static.size < size) keeps("compare $call $static")
            val arguments = static.associate { bit ->
                val source = if (single) sources.getOrNull(i * 10 + bit / 3) else null
                call + bit to (source ?: "$sources").hashCode()
            }
            val constants = static.associate { bit ->
                val value = if (single) listOf(values.getOrNull(i * 10 + bit / 3)) else values
                call + bit to value.filterNotNull()
            }
            val all = arguments + (call to static.hashCode())
            calls.add(ComposableCall(e, flag, call, all, constants))
        }
    }
    f.acceptChildrenVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitCall(expression: IrCall) {
                val t = expression.symbol.owner
                val name = t.name.asString()
                val owner = t.parentClassOrNull?.name?.asString()
                val key = t.parameters.indexOfFirst { it.name.asString() == "key" }
                val constant = expression.arguments.getOrNull(key) as? IrConst
                when {
                    // a remembered value with another calculation starts again, like in React
                    t.isCache() -> {
                        val made = (listOf(expression) + expression.usedByCalculation()).map(text)
                        shape.append('r')
                        made.forEach(shape::append)
                        layout.append('r').append(expression.comparisons())
                        if (!expression.keepsOnlyValue()) made.forEach(layout::append)
                    }
                    owner == "Composer" && name.startsWith("start") && constant != null -> {
                        keys.add(constant)
                        keeps("(${name.length}")
                    }
                    owner == "Composer" && name.startsWith("end") -> keeps(")")
                    "omposableLambda" in name && constant != null -> {
                        keys.add(constant)
                        keeps("L")
                    }
                    t.isComposable() -> composable(expression)
                    else -> t.movedLambda()?.takeIf(moved::add)?.acceptVoid(this)
                }
                expression.acceptChildrenVoid(this)
            }
        }
    )
    return Slots(keys, sha(shape.toString()), calls, foldedFlags, layout.toString())
}

/**
 * How the condition of a remembered value compares its keys, but not with what: every comparison
 * can take a place of its own, and the flags around one decide whether it does.
 */
private fun IrCall.comparisons(): String {
    val found = StringBuilder()
    arguments[1]?.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitConst(expression: IrConst) {
                found.append("${expression.value} ")
            }

            override fun visitGetValue(expression: IrGetValue) {
                found.append("${expression.symbol.owner.name} ")
            }

            override fun visitCall(expression: IrCall) {
                val t = expression.symbol.owner
                found.append("${t.name} ")
                if (t.parentClassOrNull?.name?.asString() != "Composer")
                    expression.acceptChildrenVoid(this)
            }
        }
    )
    return found.toString()
}

/** What Compose makes of `remember` and of a lambda that captures something. */
internal fun IrFunction.isCache() =
    kotlinFqName.asString() == "androidx.compose.runtime.cache" && parameters.size == 3

/** Kotlin can fold a concatenation after Compose has marked its only argument as computed. */
private fun IrCall.foldedStringFlags(single: Boolean, indexOfMask: Int, size: Int): IrConst? {
    if (!single || indexOfMask != 0 || size != 1) return null
    val parts = (arguments.firstOrNull() as? IrStringConcatenation)?.arguments ?: return null
    if ((parts.singleOrNull() as? IrConst)?.value !is String) return null
    val index = symbol.owner.parameters.indexOfFirst { it.name.asString() == "\$changed" }
    return (arguments.getOrNull(index) as? IrConst)?.takeIf { it.value == 0 }
}

/** Compose has three bits for every argument, and 011 means that it never changes. */
private fun staticBits(flags: IrConst) =
    (1..28 step 3).filter { (flags.value as Int) ushr it and 7 == 3 }

/** The constant with [staticBits], also if the flags of other arguments are added with `or`. */
private fun IrExpression.staticFlags(): IrConst? =
    when {
        this is IrConst -> takeIf { value is Int && staticBits(it).isNotEmpty() }
        this is IrCall && symbol.owner.name.asString() == "or" ->
            arguments.firstNotNullOfOrNull { it?.staticFlags() }
        else -> null
    }

internal fun IrFunction.isComposable() = parameters.any { it.name.asString() == "\$composer" }

/**
 * What a remembered value is made from: the local values, functions and classes that its
 * calculation uses, and the lambdas that Compose has moved into objects, also through each other.
 * Compose calculates it again if a value in its condition changes. It leaves out what it takes for
 * constant, such as `val step = 1`, but an update can change that.
 */
internal fun IrCall.usedByCalculation(): List<IrElement> {
    val (condition, calculation) = arguments.takeLast(2)
    val watched = HashSet<IrElement>()
    condition?.acceptVoid(LocalUses { watched.add(it) })
    val found = LinkedHashSet<IrElement>()
    val open = ArrayDeque(listOfNotNull<IrElement>(calculation))
    while (open.isNotEmpty()) open
        .removeFirst()
        .acceptVoid(LocalUses { if (it !in watched && found.add(it)) open += it })
    return found.toList()
}

/**
 * Calls [use] for every local variable, function and class, and every [movedLambda] in the code.
 */
private class LocalUses(private val use: (IrElement) -> Unit) : IrVisitorVoid() {
    override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

    override fun visitGetValue(expression: IrGetValue) {
        (expression.symbol.owner as? IrVariable)?.let(use)
    }

    override fun visitMemberAccess(expression: IrMemberAccessExpression<*>) {
        when (val owner = expression.symbol.owner) {
            is IrSimpleFunction -> if (owner.isLocal) use(owner) else owner.movedLambda()?.let(use)
            is IrConstructor -> owner.parentAsClass.takeIf { it.isInsideCode() }?.let(use)
        }
        super.visitMemberAccess(expression)
    }
}

/**
 * Compose moves lambdas that capture nothing into objects of their own: the lambda behind it. The
 * getter makes it when somebody asks for it the first time, in older versions the object does. The
 * code may also keep such a lambda in a `val` of a file or an object.
 */
internal fun IrSimpleFunction.movedLambda(): IrExpression? {
    val property = correspondingPropertySymbol?.owner ?: return null
    val field = property.backingField ?: return null
    val owner = parentClassOrNull
    if (owner?.holdsMovedLambdas() != true) {
        if (property.isVar || property.isDelegated || !isDefaultAccessor()) return null
        if (owner != null && owner.kind != ClassKind.OBJECT) return null
        val getter = (field.initializer?.expression as? IrCall)?.symbol?.owner
        return getter?.takeIf { it.parentClassOrNull?.holdsMovedLambdas() == true }?.movedLambda()
    }
    var made = field.initializer?.expression
    body?.acceptChildrenVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitSetField(expression: IrSetField) {
                if (expression.symbol == field.symbol) made = expression.value
            }
        }
    )
    return made
}

/** The object for the moved lambdas of a file, see [movedLambda]. */
internal fun IrClass.holdsMovedLambdas() = name.asString().startsWith("ComposableSingletons$")

/** A composable function that the running app has to run again. See `Group` in the runtime. */
internal class DirtyGroup(
    val key: Int,
    val entry: Int,
    val code: String,
    val shape: String,
    val installedShape: String?,
    val calls: Map<Int, Int>,
    val installedCalls: Map<Int, Int>,
)

/** A [Site] in the graph of [ReloadItem]s. An unprepared one keeps what it has. */
internal class SiteUse(val name: Int, val isPrepared: Boolean, val uses: Set<String>)

/**
 * A function or a start value, as far as hot reload has to know it.
 *
 * @param names what the code that uses it calls it, see [Ext]. A function also has the names of the
 *   ones that it overrides.
 * @param uses the names of what it uses itself
 * @param reason its hash if it is another one than in the installed app
 * @param group set for a composable function that Compose can run again on its own; its
 *   [DirtyGroup.code] is still empty
 * @param sites what the [group], or that of its callers, keeps from it, without [SiteUse.uses] if
 *   it can never be made again
 * @param refreshed its number in the installed app if it is in the update only because of sites, or
 *   -1
 * @param isStuck whether the update cannot contain it because of sites
 * @param layout without a group: [Slots.layout] if it is another one than in the installed app,
 *   empty if it is the same, null if nobody knows
 * @param isChanged false if the [reason] is only that it can be another one on another phone
 * @param later what the running app may not show, only in a finished part
 */
internal class ReloadItem(
    val names: Set<String>,
    val uses: Set<String>,
    val reason: String?,
    val group: DirtyGroup?,
    val sites: List<SiteUse> = emptyList(),
    val refreshed: Int = -1,
    val isStuck: Boolean = false,
    val isChanged: Boolean = false,
    val layout: String? = null,
    val later: Later? = null,
) {
    val keepsForCallers
        get() = group == null && sites.any { it.isPrepared }

    fun write(o: DataOutputStream) {
        o.many(names) { o.text(it) }
        o.many(uses) { o.text(it) }
        o.text(reason.orEmpty())
        o.many(sites) { s ->
            o.writeInt(s.name)
            o.writeBoolean(s.isPrepared)
            o.many(s.uses) { o.text(it) }
        }
        o.writeInt(refreshed)
        o.writeBoolean(isStuck)
        o.writeBoolean(isChanged)
        o.textOrNull(layout)
        o.writeBoolean(later != null)
        later?.write(o)
        o.writeBoolean(group != null)
        if (group == null) return
        o.writeInt(group.key)
        o.writeInt(group.entry)
        o.text(group.shape)
        o.text(group.installedShape.orEmpty())
        for (calls in listOf(group.calls, group.installedCalls)) o.many(calls.entries) { (k, v) ->
            o.writeInt(k)
            o.writeInt(v)
        }
    }

    companion object {
        fun read(i: DataInputStream): ReloadItem {
            val names = i.many { i.text() }.toSet()
            val uses = i.many { i.text() }.toSet()
            val reason = i.text().ifEmpty { null }
            val sites = i.many {
                SiteUse(i.readInt(), i.readBoolean(), i.many { i.text() }.toSet())
            }
            val refreshed = i.readInt()
            val isStuck = i.readBoolean()
            val isChanged = i.readBoolean()
            val layout = i.textOrNull()
            val later = if (i.readBoolean()) Later.read(i) else null
            fun item(group: DirtyGroup?) =
                ReloadItem(
                    names,
                    uses,
                    reason,
                    group,
                    sites,
                    refreshed,
                    isStuck,
                    isChanged,
                    layout,
                    later,
                )
            if (!i.readBoolean()) return item(null)
            val key = i.readInt()
            val entry = i.readInt()
            val shape = i.text()
            val installedShape = i.text().ifEmpty { null }
            val (calls, installedCalls) = List(2) { i.many { i.readInt() to i.readInt() }.toMap() }
            val group = DirtyGroup(key, entry, "", shape, installedShape, calls, installedCalls)
            return item(group)
        }

        /** An unchanged helper in a dependency can still call an edited function. */
        fun affectedNames(parts: List<Part>): Set<String> {
            val callers = HashMap<String, MutableList<ReloadItem>>()
            val open = ArrayDeque<String>()
            parts.flatMapTo(open) { it.affectedUses }
            for (p in parts) for (item in p.reload) {
                if (item.reason != null) open.addAll(item.names)
                for (name in item.uses) callers.getOrPut(name) { ArrayList() }.add(item)
            }
            val affected = HashSet<String>()
            while (open.isNotEmpty()) {
                val name = open.removeFirst()
                if (affected.add(name))
                    for (caller in callers[name].orEmpty()) open.addAll(caller.names)
            }
            return affected
        }

        /**
         * The names of what changed and of all that uses it, up to the composable functions that
         * run again on their own.
         */
        fun reached(items: List<ReloadItem>): Set<String> {
            val own = items.filter { it.group == null }
            val open = own.filter { it.isChanged }.flatMapTo(ArrayDeque()) { it.names }
            val reached = HashSet<String>()
            if (open.isEmpty()) return reached
            val callers = HashMap<String, MutableList<ReloadItem>>()
            for (i in own) for (n in i.uses) callers.getOrPut(n) { ArrayList() }.add(i)
            while (open.isNotEmpty()) {
                val name = open.removeFirst()
                if (reached.add(name)) for (i in callers[name].orEmpty()) open.addAll(i.names)
            }
            return reached
        }

        /** Those with a group that keeps a prepared value of a function without one. */
        fun callers(items: List<ReloadItem>): Set<ReloadItem> {
            val open = items.filter { it.keepsForCallers }.flatMapTo(ArrayDeque()) { it.names }
            val found = LinkedHashSet<ReloadItem>()
            if (open.isEmpty()) return found
            val users = HashMap<String, MutableList<ReloadItem>>()
            for (i in items) for (n in i.uses) users.getOrPut(n) { ArrayList() }.add(i)
            val seen = HashSet<String>()
            while (open.isNotEmpty()) {
                val name = open.removeFirst()
                if (seen.add(name))
                    for (i in users[name].orEmpty()) if (i.group == null) open.addAll(i.names)
                    else found.add(i)
            }
            return found
        }

        fun byName(items: List<ReloadItem>): Map<String, List<ReloadItem>> {
            val all = HashMap<String, ArrayList<ReloadItem>>()
            for (i in items) for (n in i.names) all.getOrPut(n) { ArrayList() }.add(i)
            return all
        }

        /** Everything behind [uses], up to the composable functions that run again themselves. */
        fun behind(
            uses: Collection<String>,
            byName: Map<String, List<ReloadItem>>,
        ): Set<ReloadItem> {
            val found = LinkedHashSet<ReloadItem>()
            val open = uses.flatMapTo(ArrayDeque()) { byName[it].orEmpty() }
            while (open.isNotEmpty()) {
                val i = open.removeFirst()
                if (i.group == null && found.add(i)) for (n in i.uses) byName[n]?.let(open::addAll)
            }
            return found
        }

        /**
         * The composable functions for which something that changed matters, with a hash of all of
         * that. Two updates with the same hash for a function look the same there.
         */
        fun dirty(parts: List<Part>): List<DirtyGroup> {
            val byName = byName(parts.flatMap { it.reload })
            return parts.flatMap { p ->
                val ids = p.entries.mapTo(HashSet()) { it.id }
                p.reload.mapNotNull { i ->
                    val entry = i.group?.entry ?: return@mapNotNull null
                    dirty(i, byName, p, isInUpdate = entry < 0 || entry in ids)
                }
            }
        }

        private fun dirty(
            item: ReloadItem,
            byName: Map<String, List<ReloadItem>>,
            part: Part,
            isInUpdate: Boolean,
        ): DirtyGroup? {
            val own = item.group ?: return null
            // another composable function with a group runs again on its own
            val behind = behind(item.uses, byName) + item
            // The runtime asks the function with the group, so the others need it in the update.
            val more = if (isInUpdate) behind.filter { it.keepsForCallers } else emptyList()
            val sites =
                (more + item)
                    .flatMap { i -> i.sites.map { i to it } }
                    .associate { (i, site) ->
                        val code = if (site.isPrepared) behind(site.uses, byName) else emptySet()
                        // An edit in a function without a group cannot start that function anew.
                        val own = if (site.isPrepared && i.layout != null) setOf(i) else emptySet()
                        site.name to (code + own).mapNotNull { it.reason }.sorted()
                    }
            // Compose keeps it all in one row, so another number of values moves those of the
            // caller.
            val moved =
                behind.filterNot { it.layout.isNullOrEmpty() }.map { it.names.first() + it.layout }
            val shape =
                if (moved.isEmpty()) own.shape
                else sha(own.shape + moved.sorted().joinToString("\n"))
            val reasons = (behind.mapNotNull { it.reason } + sites.values.flatten()).distinct()
            // An argument already has a hash of its own source.
            val calls =
                own.calls +
                    sites.mapValues { (name, code) ->
                        (own.calls[name] ?: 0) + if (code.isEmpty()) 0 else code.hashCode()
                    }
            return if (reasons.isEmpty()) null
            else
                DirtyGroup(
                    own.key,
                    if (own.entry < 0) -1 else part.at(own.entry),
                    sha(reasons.sorted().joinToString("\n")),
                    shape,
                    own.installedShape,
                    calls,
                    // the installed app knows nothing of a new argument
                    (sites.keys - own.calls.keys).associateWith { 0 } + own.installedCalls,
                )
        }
    }
}

/**
 * Prepares an update of the running app: which functions Compose can run again on their own, and
 * what each of them uses.
 */
internal class HotReload(
    private val items: List<Item>,
    private val installed: Map<String, InstalledSlots>,
    private val refresh: Refresh,
) {
    /** What to write instead of the constant keys of groups, see [Gen.groupKeys]. */
    val keptKeys = IdentityHashMap<IrConst, Int>()

    /** The constants of [ComposableCall.flags] and the name of their call. */
    val callFlags = IdentityHashMap<IrConst, Int>()

    private val slots = IdentityHashMap<Item, Slots>()

    init {
        for (i in items) if (i.fn != null) refresh.slotsOf(i).first?.let { slots[i] = it }
        callFlags += refresh.flags
        // Compose derives the keys of groups from their place in the source file, so an edit would
        // give new keys to all groups behind it, and their state would be lost. Groups that have
        // the same shape as before get the same keys as before.
        for ((item, own) in slots) {
            for (flags in own.folded) keptKeys[flags] = 6
            for (call in own.calls) call.flags?.let { callFlags[it] = call.name }
            val old = installed[item.key]?.takeIf { it.shape == own.shape }
            for ((n, key) in own.keys.withIndex()) keptKeys[key] =
                old?.keys?.get(n)
                    ?: if (n == 0) key.value as Int else "${item.key} ${own.shape} $n".hashCode()
        }
    }

    /**
     * @param different the changed and the new ones
     * @param at the number of a function in the installed app, -1 for a new one
     * @param more code that other modules use, by name
     * @param changed those of [different] that are not there only for another phone
     * @param later see [ReloadItem.later]
     */
    fun items(
        different: Set<Item>,
        at: (Item) -> Int,
        more: Map<String, GFn>,
        changed: Set<Item> = different,
        later: (Item) -> Later? = { null },
    ): List<ReloadItem> {
        fun Set<String>.forAll() = mapTo(LinkedHashSet(), Keys::forAll)
        return items.map { i ->
            val layout = if (i.fn == null) null else refresh.layoutOf(i)
            // the code of an inline function belongs to its callers
            val own = slots[i]?.takeIf { i.fn?.isInline != true && layout == null }
            val group = own?.let { group(i, it, at(i)) }
            ReloadItem(
                names(i).forAll(),
                uses(i.g).forAll(),
                if (i in different) i.key + "=" + i.hash else null,
                group,
                if (i.fn == null) emptyList()
                else
                    refresh.slotsOf(i).second.map { s ->
                        if (refresh.canPrepare(i, s))
                            SiteUse(s.name, refresh.isPrepared(s), s.uses.forAll())
                        else SiteUse(s.name, false, emptySet())
                    },
                if (refresh.isOnlyRefreshed(i)) i.id else -1,
                isStuck = i.fn != null && !refresh.canPrepare(i),
                isChanged = i in changed,
                layout = layout,
                later = later(i),
            )
        } + more.map { (name, f) -> ReloadItem(setOf(name).forAll(), uses(f).forAll(), null, null) }
    }

    private fun group(i: Item, own: Slots, entry: Int) =
        DirtyGroup(
            own.keys[0].value as Int,
            entry,
            "",
            own.shape,
            installed[i.key]?.shape,
            own.arguments,
            installed[i.key]?.calls.orEmpty(),
        )

    private fun names(i: Item): Set<String> {
        val f = i.fn
        if (f != null)
            return (listOf(f) + (f as? IrSimpleFunction)?.allOverridden().orEmpty()).mapTo(
                LinkedHashSet()
            ) {
                "fn:" + Keys.fn(it)
            }
        val p = (i.owner as? IrField)?.correspondingPropertySymbol?.owner
        // it runs when somebody creates an object
        val constructors =
            when {
                i.owner is IrConstructor -> listOf(i.owner)
                i.params.isEmpty() -> emptyList()
                else -> i.owner.parentClassOrNull?.constructors?.toList().orEmpty()
            }
        return (listOfNotNull(p?.getter, p?.setter) + constructors).mapTo(linkedSetOf(i.key)) {
            "fn:" + Keys.fn(it)
        }
    }

    private fun uses(code: GFn?): Set<String> {
        val found = LinkedHashSet<String>()
        val seen = HashSet<Any>()
        fun function(f: GFn) {
            if (!seen.add(f)) return
            f.ext?.let { found.add(it.name) }
            for (x in f.fixes) when (val v = x.v) {
                is GFn -> function(v)
                is GCls -> if (seen.add(v)) (v.methods.values + v.bridge.values).forEach(::function)
                is GStatic -> v.init?.let(::function)
                is IrFunction -> found.add("fn:" + Keys.fn(v))
                is Callee -> found.add("fn:" + v.key)
                is String ->
                    if (x.kind == 'N' && v.startsWith("gf:")) found.add("init:" + v.substring(3))
            }
        }
        code?.let(::function)
        return found
    }
}

/** Visit prerequisites before their consumers, preserving input order for independent values. */
internal fun <T> dependencyOrder(roots: Collection<T>, reads: (T) -> Iterable<T>): List<T> {
    val seen = HashSet<T>()
    val ordered = ArrayList<T>()
    fun visit(item: T) {
        if (!seen.add(item)) return
        reads(item).forEach(::visit)
        ordered.add(item)
    }
    roots.forEach(::visit)
    return ordered
}
