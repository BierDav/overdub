@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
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
internal fun slots(f: IrFunction, text: (IrElement) -> String): Slots? {
    if (!f.isComposable()) return null
    val keys = ArrayList<IrConst>()
    val calls = ArrayList<ComposableCall>()
    val count = HashMap<String, Int>()
    val self = Keys.fn(f)
    val shape = StringBuilder()
    val moved = HashSet<IrElement>()
    /** The source of an argument, also of a lambda that Compose has moved into an object. */
    fun source(e: IrExpression): String =
        text(e) + ((e as? IrCall)?.symbol?.owner?.movedLambda()?.let(text) ?: "")
    fun composable(e: IrCall) {
        val t = e.symbol.owner
        val flags = ArrayList<IrConst?>()
        val sources = ArrayList<String>()
        for ((p, a) in t.parameters.zip(e.arguments)) {
            val name = p.name.asString()
            if (name.startsWith("\$changed")) flags.add(a?.staticFlags())
            else if (name != "\$composer") sources.add(a?.let(::source).orEmpty())
            // UIKitView, AndroidView and the like call this once and keep the view
            if (name == "factory" && a != null) shape.append('f').append(source(a))
        }
        val name = Keys.fn(t)
        val n = count.merge(name, 1, Int::plus)
        // Compose has its own place for receivers, so there all arguments count as one
        val single = t.parameters.all { it.kind == IrParameterKind.Regular }
        for ((i, flag) in flags.withIndex()) {
            // the space at the end leaves room for the bits between two names
            val call = "$self $name $n $i ".hashCode()
            val static = flag?.let(::staticBits).orEmpty()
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
 * Finds out for an update of the running app which composable functions show something else now:
 * the changed ones, and those that use changed functions or values.
 */
internal class HotReload(
    private val g: Gen,
    private val items: List<Item>,
    private val installed: Map<String, InstalledSlots>,
    text: (IrElement) -> String,
) {
    /** What to write instead of the constant keys of groups, see [Gen.groupKeys]. */
    val keptKeys = IdentityHashMap<IrConst, Int>()

    /** The constants of [ComposableCall.flags] and the name of their call. */
    val callFlags = IdentityHashMap<IrConst, Int>()

    private val slots = IdentityHashMap<Item, Slots>()
    private val byFunction = IdentityHashMap<IrFunction, Item>()
    private val byField = HashMap<String, Item>()
    private val overriding = HashMap<IrFunction, ArrayList<Item>>()
    private val uses = IdentityHashMap<Item, Set<Item>>()

    init {
        for (i in items) {
            val f = i.fn
            if (f != null) {
                byFunction[f] = i
                slots(f, text)?.let { slots[i] = it }
                if (f is IrSimpleFunction)
                    for (o in f.allOverridden()) overriding.getOrPut(o) { ArrayList() }.add(i)
            } else if (i.kind == "init") byField[Keys.fld(i.owner as IrField)] = i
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

    private fun uses(i: Item): Set<Item> =
        uses.getOrPut(i) {
            val found = LinkedHashSet<Item>()
            val seen = HashSet<Any>()
            fun function(f: GFn) {
                if (!seen.add(f)) return
                for (x in f.fixes) when (val v = x.v) {
                    is GFn -> function(v)
                    is GCls ->
                        if (seen.add(v)) (v.methods.values + v.bridge.values).forEach(::function)
                    is GStatic -> v.init?.let(::function)
                    is IrFunction -> {
                        byFunction[v]?.let(found::add)
                        overriding[v]?.let(found::addAll)
                        (v as? IrSimpleFunction)
                            ?.correspondingPropertySymbol
                            ?.owner
                            ?.backingField
                            ?.let { byField[Keys.fld(it)] }
                            ?.let(found::add)
                        if (v.isInline && v.body != null) function(g.function(v))
                    }
                    is String -> if (x.kind == 'N') byField[v.removePrefix("gf:")]?.let(found::add)
                }
            }
            i.g?.let(::function)
            found
        }

    /**
     * The composable functions for which something in [different] matters, with a hash of all of
     * that. Two updates with the same hash for a function look the same there.
     *
     * @param entry the number of a function in the installed app, -1 for a new one
     */
    fun dirty(different: Set<Item>, entry: (Item) -> Int): List<DirtyGroup> =
        slots.mapNotNull { (item, own) ->
            val behind = LinkedHashSet<Item>()
            val open = ArrayDeque(listOf(item))
            while (open.isNotEmpty()) {
                val i = open.removeFirst()
                // another composable function with a group runs again on its own
                if (i !== item && i in slots || !behind.add(i)) continue
                open.addAll(uses(i))
            }
            val reasons = behind.filter { it in different }.map { it.key + "=" + it.hash }.sorted()
            if (reasons.isEmpty()) null
            else
                DirtyGroup(
                    own.keys[0].value as Int,
                    entry(item),
                    sha(reasons.joinToString("\n")),
                    own.shape,
                    installed[item.key]?.shape,
                    own.arguments,
                    installed[item.key]?.calls.orEmpty(),
                )
        }
}
