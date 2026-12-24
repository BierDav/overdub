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
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.many
import at.quickme.overdub.compiler.parts.text
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.IdentityHashMap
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
internal class Slots(val keys: List<IrConst>, val shape: String, val calls: List<ComposableCall>)

/**
 * A call for which Compose knows at compile time that some arguments never change. That is not true
 * for an update, so the runtime has to find the calls with other arguments.
 *
 * @property name the called function and which of its calls this is
 * @property arguments a hash of their source code
 * @property flags the constants that tell the called function which arguments never change
 */
internal class ComposableCall(val name: Int, val arguments: Int, val flags: List<IrConst>)

/** The [Slots] that the installed app has, from its manifest. */
internal class InstalledSlots(val keys: List<Int>, val shape: String, val calls: Map<Int, Int>)

/** Null if [f] has no group of its own and thus belongs to that of its caller. */
internal fun slots(f: IrFunction, text: (IrElement) -> String): Slots? {
    if (!f.isComposable()) return null
    val keys = ArrayList<IrConst>()
    val calls = ArrayList<ComposableCall>()
    val count = HashMap<String, Int>()
    val self = Keys.forAll(Keys.fn(f))
    val shape = StringBuilder()
    /** The source of an argument, also of a lambda that Compose has moved into an object. */
    fun source(e: IrExpression): String =
        text(e) + ((e as? IrCall)?.symbol?.owner?.movedLambda()?.let(text) ?: "")
    fun composable(e: IrCall) {
        val t = e.symbol.owner
        val flags = ArrayList<IrConst>()
        val source = StringBuilder()
        for ((p, a) in t.parameters.zip(e.arguments)) {
            val name = p.name.asString()
            if (name.startsWith("\$changed"))
                (a as? IrConst)?.takeIf { hasStatic(it.value as Int) }?.let(flags::add)
            else if (name != "\$composer" && a != null) source.append(source(a)).append(';')
            // UIKitView, AndroidView and the like call this once and keep the view
            if (name == "factory" && a != null) shape.append('f').append(source(a))
        }
        val name = Keys.fn(t)
        val n = count.merge(name, 1, Int::plus)
        if (flags.isNotEmpty())
            calls.add(
                ComposableCall("$self $name $n".hashCode(), source.toString().hashCode(), flags)
            )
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
                    name == "cache" && t.isTopLevel -> shape.append('r').append(text(expression))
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
                    else -> t.movedLambda()?.acceptVoid(this)
                }
                expression.acceptChildrenVoid(this)
            }
        }
    )
    return if (keys.isEmpty()) null else Slots(keys, sha(shape.toString()), calls)
}

/** Compose has three bits for every argument, and 011 means that it never changes. */
private fun hasStatic(flags: Int) = (1..28 step 3).any { flags ushr it and 7 == 3 }

private fun IrFunction.isComposable() = parameters.any { it.name.asString() == "\$composer" }

/** Compose moves lambdas that capture nothing into objects of their own: the lambda behind it. */
private fun IrSimpleFunction.movedLambda(): IrExpression? =
    correspondingPropertySymbol
        ?.owner
        ?.takeIf {
            parentClassOrNull?.name?.asString()?.startsWith("ComposableSingletons$") == true
        }
        ?.backingField
        ?.initializer
        ?.expression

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
        for (i in items) i.fn?.let { f -> slots(f, text)?.let { slots[i] = it } }
        // Compose derives the keys of groups from their place in the source file, so an edit would
        // give new keys to all groups behind it, and their state would be lost. Groups that have
        // the same shape as before get the same keys as before.
        for ((item, own) in slots) {
            for (call in own.calls) for (flag in call.flags) callFlags[flag] = call.name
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
            own.calls.associate { it.name to it.arguments },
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
