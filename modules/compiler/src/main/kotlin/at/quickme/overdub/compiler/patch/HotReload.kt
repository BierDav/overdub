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
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.sha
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
    val self = Keys.fn(f)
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
                    t.kotlinFqName.asString() == "androidx.compose.runtime.cache" -> {
                        shape.append('r').append(text(expression))
                        expression.usedByLambda().forEach { shape.append(text(it)) }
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

/**
 * If this remembers a lambda: the local values, functions and classes that the lambda uses, and the
 * lambdas that Compose has moved into objects, also through each other. Compose makes the lambda
 * again if a value in its condition changes. It leaves out what it takes for constant, such as `val
 * step = 1`, but an update can change that.
 */
private fun IrCall.usedByLambda(): List<IrElement> {
    val (condition, block) = arguments.takeLast(2)
    val made = (block as? IrFunctionExpression)?.function?.body?.statements?.singleOrNull()
    var lambda = (made as? IrReturn)?.value
    while (lambda is IrTypeOperatorCall) lambda = lambda.argument
    if (lambda !is IrFunctionExpression && lambda !is IrRichFunctionReference) return emptyList()
    val watched = HashSet<IrElement>()
    condition?.acceptVoid(LocalUses { watched.add(it) })
    val found = LinkedHashSet<IrElement>()
    val open = ArrayDeque(listOf<IrElement>(lambda))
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
 * getter makes it when somebody asks for it the first time, in older versions the object does.
 */
internal fun IrSimpleFunction.movedLambda(): IrExpression? {
    if (parentClassOrNull?.name?.asString()?.startsWith("ComposableSingletons$") != true)
        return null
    val field = correspondingPropertySymbol?.owner?.backingField ?: return null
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
            for (call in own.calls) for (flag in call.flags) callFlags[flag] = call.name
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
                    own.calls.associate { it.name to it.arguments },
                    installed[item.key]?.calls.orEmpty(),
                )
        }
}
