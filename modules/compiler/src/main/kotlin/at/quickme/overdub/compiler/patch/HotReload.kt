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
internal class Slots(val keys: List<IrConst>, val shape: String, val calls: List<ComposableCall>) {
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
 */
internal class ComposableCall(val flags: IrConst?, val name: Int, val arguments: Map<Int, Int>)

/** The [Slots] that the installed app has, from its manifest. */
internal class InstalledSlots(val keys: List<Int>, val shape: String, val calls: Map<Int, Int>)

/** Null if [f] has no group of its own and thus belongs to that of its caller. */
internal fun slots(
    f: IrFunction,
    installed: Map<Int, Int> = emptyMap(),
    replacements: MutableMap<IrConst, Int>? = null,
    text: (IrElement) -> String,
): Slots? {
    if (!f.isComposable()) return null
    val keys = ArrayList<IrConst>()
    val calls = ArrayList<ComposableCall>()
    val count = HashMap<String, Int>()
    val self = Keys.forAll(Keys.fn(f))
    val shape = StringBuilder()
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
        for ((p, a) in t.parameters.zip(e.arguments)) {
            val name = p.name.asString()
            if (name.startsWith("\$changed")) {
                flags.add(a?.staticFlags())
                // A computed argument can take a comparison slot before the first remember.
                // Forwarded arguments get their flags from the caller, so keep the whole mask.
                if (a != null && a !is IrConst)
                    shape.append("flags $callee $n $name ").append(text(a))
            } else if (name.startsWith("\$default")) {
                if (a is IrConst && a.value != 0)
                    shape.append("default $callee $n $name ").append(a.value)
            } else if (name != "\$composer") sources.add(a?.let(::source).orEmpty())
            // UIKitView, AndroidView and the like call this once and keep the view
            if (name == "factory" && a != null) shape.append('f').append(source(a))
        }
        // Compose has its own place for receivers, so there all arguments count as one
        val single = t.parameters.all { it.kind == IrParameterKind.Regular }
        for ((i, original) in flags.withIndex()) {
            // the space at the end leaves room for the bits between two names
            val call = "$self $callee $n $i ".hashCode()
            val folded =
                if (call + 1 in installed) e.foldedStringFlags(single, i, sources.size) else null
            val flag = folded ?: original
            if (folded != null) replacements?.put(folded, 6)
            val static = if (folded != null) listOf(1) else flag?.let(::staticBits).orEmpty()
            // A call with only constants needs no comparison slots. Adding or removing one
            // should leave the other remembered values alone.
            val size = (sources.size - i * 10).coerceIn(0, 10)
            if (static.size < size) shape.append("compare $call $static")
            val arguments = static.associate { bit ->
                val source = if (single) sources.getOrNull(i * 10 + bit / 3) else null
                call + bit to (source ?: "$sources").hashCode()
            }
            calls.add(ComposableCall(flag, call, arguments + (call to static.hashCode())))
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
                    t.kotlinFqName.asString() == "androidx.compose.runtime.cache" &&
                        t.parameters.size == 3 -> {
                        shape.append('r').append(text(expression))
                        expression.usedByCalculation().forEach { shape.append(text(it)) }
                    }
                    owner == "Composer" && name.startsWith("start") && constant != null -> {
                        keys.add(constant)
                        shape.append('(').append(name.length)
                    }
                    owner == "Composer" && name.startsWith("end") -> shape.append(')')
                    "omposableLambda" in name && constant != null -> {
                        keys.add(constant)
                        shape.append('L')
                    }
                    t.isComposable() -> composable(expression)
                    else -> t.movedLambda()?.takeIf(moved::add)?.acceptVoid(this)
                }
                expression.acceptChildrenVoid(this)
            }
        }
    )
    return if (keys.isEmpty()) null else Slots(keys, sha(shape.toString()), calls)
}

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

private fun IrFunction.isComposable() = parameters.any { it.name.asString() == "\$composer" }

/**
 * What a remembered value is made from: the local values, functions and classes that its
 * calculation uses, and the lambdas that Compose has moved into objects, also through each other.
 * Compose calculates it again if a value in its condition changes. It leaves out what it takes for
 * constant, such as `val step = 1`, but an update can change that.
 */
private fun IrCall.usedByCalculation(): List<IrElement> {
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

/**
 * A function or a start value, as far as hot reload has to know it.
 *
 * @param names what the code that uses it calls it, see [Ext]. A function also has the names of the
 *   ones that it overrides.
 * @param uses the names of what it uses itself
 * @param reason its hash if it is another one than in the installed app
 * @param group set for a composable function that Compose can run again on its own; its
 *   [DirtyGroup.code] is still empty
 */
internal class ReloadItem(
    val names: Set<String>,
    val uses: Set<String>,
    val reason: String?,
    val group: DirtyGroup?,
) {
    fun write(o: DataOutputStream) {
        o.many(names) { o.text(it) }
        o.many(uses) { o.text(it) }
        o.text(reason.orEmpty())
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
            if (!i.readBoolean()) return ReloadItem(names, uses, reason, null)
            val key = i.readInt()
            val entry = i.readInt()
            val shape = i.text()
            val installedShape = i.text().ifEmpty { null }
            val (calls, installedCalls) = List(2) { i.many { i.readInt() to i.readInt() }.toMap() }
            val group = DirtyGroup(key, entry, "", shape, installedShape, calls, installedCalls)
            return ReloadItem(names, uses, reason, group)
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
         * The composable functions for which something that changed matters, with a hash of all of
         * that. Two updates with the same hash for a function look the same there.
         */
        fun dirty(parts: List<Part>): List<DirtyGroup> {
            val byName = HashMap<String, ArrayList<ReloadItem>>()
            for (p in parts) for (i in p.reload) for (n in i.names) byName
                .getOrPut(n) { ArrayList() }
                .add(i)
            return parts.flatMap { p -> p.reload.mapNotNull { dirty(it, byName, p) } }
        }

        private fun dirty(
            item: ReloadItem,
            byName: Map<String, List<ReloadItem>>,
            part: Part,
        ): DirtyGroup? {
            val own = item.group ?: return null
            val behind = LinkedHashSet<ReloadItem>()
            val open = ArrayDeque(listOf(item))
            while (open.isNotEmpty()) {
                val i = open.removeFirst()
                // another composable function with a group runs again on its own
                if (i !== item && i.group != null || !behind.add(i)) continue
                for (n in i.uses) byName[n]?.let(open::addAll)
            }
            val reasons = behind.mapNotNull { it.reason }.sorted()
            return if (reasons.isEmpty()) null
            else
                DirtyGroup(
                    own.key,
                    if (own.entry < 0) -1 else part.at(own.entry),
                    sha(reasons.joinToString("\n")),
                    own.shape,
                    own.installedShape,
                    own.calls,
                    own.installedCalls,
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
    text: (IrElement) -> String,
) {
    /** What to write instead of the constant keys of groups, see [Gen.groupKeys]. */
    val keptKeys = IdentityHashMap<IrConst, Int>()

    /** The constants of [ComposableCall.flags] and the name of their call. */
    val callFlags = IdentityHashMap<IrConst, Int>()

    private val slots = IdentityHashMap<Item, Slots>()

    init {
        for (i in items) i.fn?.let { f ->
            slots(f, installed[i.key]?.calls.orEmpty(), keptKeys, text)?.let { slots[i] = it }
        }
        // Compose derives the keys of groups from their place in the source file, so an edit would
        // give new keys to all groups behind it, and their state would be lost. Groups that have
        // the same shape as before get the same keys as before.
        for ((item, own) in slots) {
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
     */
    fun items(
        different: Set<Item>,
        at: (Item) -> Int,
        more: Map<String, GFn>,
    ): List<ReloadItem> {
        fun Set<String>.forAll() = mapTo(LinkedHashSet(), Keys::forAll)
        return items.map { i ->
            ReloadItem(
                names(i).forAll(),
                uses(i.g).forAll(),
                if (i in different) i.key + "=" + i.hash else null,
                // the code of an inline function belongs to its callers
                slots[i]?.takeIf { i.fn?.isInline != true }?.let { group(i, it, at(i)) },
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
        return listOfNotNull(p?.getter, p?.setter).mapTo(linkedSetOf(i.key)) { "fn:" + Keys.fn(it) }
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
