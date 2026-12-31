@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.many
import at.quickme.overdub.compiler.parts.text
import java.io.DataInputStream
import java.io.DataOutputStream
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * What somebody has to know if this code changed, because the running app does not show it. Only
 * what is certain counts: a warning that is wrong once is not read the next time.
 *
 * @param title what people call it
 * @param calls what it calls itself, once and at once: not in a loop, a lambda or an object
 * @param others what it calls as well, but maybe again or later
 * @param state the same for the objects that it remembers and that may hold state
 * @param content what is behind values that it remembers, if it is a property with content that
 *   cannot be replaced
 * @param routes a hash of the routes that it gives to `NavHost`, or empty
 */
internal class Later(
    val role: Role,
    val title: String,
    val calls: Set<String>,
    val others: Set<String>,
    val state: Set<String>,
    val content: Set<String>,
    val routes: String,
) {
    enum class Role {
        /** Runs when the app starts, and never again. */
        START,
        /** iOS calls it to get a screen, if no other code does. Nobody knows when or how often. */
        CONTROLLER,
        /** The start of an object, when somebody uses it for the first time. */
        OBJECT,
        /** A function that runs only with one of these if nothing else calls it. */
        FUNCTION,
        /** A start value that cannot be computed again. */
        VALUE,
        VIEW_MODEL,
        OTHER,
    }

    fun write(o: DataOutputStream) {
        o.writeByte(role.ordinal)
        o.text(title)
        o.many(calls) { o.text(it) }
        o.many(others) { o.text(it) }
        o.many(state) { o.text(it) }
        o.many(content) { o.text(it) }
        o.text(routes)
    }

    companion object {
        fun read(i: DataInputStream) =
            Later(
                Role.entries[i.readByte().toInt()],
                i.text(),
                i.many { i.text() }.toSet(),
                i.many { i.text() }.toSet(),
                i.many { i.text() }.toSet(),
                i.many { i.text() }.toSet(),
                i.text(),
            )

        /**
         * Lines for the report: a kind, a name and a hash that is another one after each edit. With
         * a `-` in front of the kind it is true no more, because that part of the UI started anew.
         * There is one of these without a name whenever anything did.
         */
        fun report(parts: List<Part>): String {
            val items = parts.flatMap { it.reload }
            // Then the whole UI starts again, and nothing remembers anything.
            val notes = Notes(items, parts.any { it.replaces })
            val anew = if (notes.isAllKept) "" else "later: -state\t\t\n"
            return anew +
                notes.all().joinToString("") { (kind, title, hash) ->
                    "later: $kind\t$title\t${sha(hash).take(16)}\n"
                }
        }
    }
}

private class Notes(private val items: List<ReloadItem>, isNewUi: Boolean) {
    private val byName = ReloadItem.byName(items)

    /** A function that starts anew takes everything below it along, so nobody can be sure. */
    val isAllKept =
        !isNewUi &&
            items.none { i ->
                // Without a group, it has its places in those of its callers.
                !i.layout.isNullOrEmpty() ||
                    i.group?.installedShape.let { it != null && it != i.group?.shape }
            }

    private fun reasonsOf(some: Collection<ReloadItem>) =
        some.filter { it.isChanged }.mapNotNull { it.reason }.distinct().sorted()

    fun all(): List<Triple<String, String, String>> {
        val found = LinkedHashMap<Pair<String, String>, List<String>>()
        fun add(kind: String, title: String, reasons: List<String>) {
            if (reasons.isNotEmpty()) found.merge(kind to title, reasons, List<String>::plus)
        }
        val start = onlyWith(Later.Role.START)
        for (i in start) add("start", i.later!!.title, reasonsOf(listOf(i)))
        val used =
            onlyWith(
                Later.Role.START,
                Later.Role.CONTROLLER,
                Later.Role.OBJECT,
                Later.Role.VALUE,
            )
        for (i in used - start) add("used", i.later!!.title, reasonsOf(listOf(i)))
        for (i in items) {
            val later = i.later ?: continue
            if (later.role == Later.Role.VIEW_MODEL)
                add("viewModel", later.title, reasonsOf(listOf(i)))
            // A view model has a note of its own.
            val behind =
                calledBy(later.state).filter { it.later?.role != Later.Role.VIEW_MODEL } +
                    ReloadItem.behind(later.content, byName)
            add(if (isAllKept) "state" else "-state", later.title, reasonsOf(behind))
            // Nobody knows the routes before, so whoever reads this compares the hashes.
            if (later.routes.isNotEmpty()) add("routes", later.title, listOf(later.routes))
        }
        return found.map { (key, reasons) ->
            Triple(key.first, key.second, reasons.joinToString("\n"))
        }
    }

    private val users =
        HashMap<String, LinkedHashSet<ReloadItem>>().also { all ->
            // The code of some functions is not in the graph, but what they call is.
            for (i in items) for (n in
                i.uses + i.later?.calls.orEmpty() + i.later?.others.orEmpty()) all.getOrPut(n) {
                    LinkedHashSet()
                }
                .add(i)
        }

    /** What has one of the [roles], and the functions that nothing else calls. */
    private fun onlyWith(vararg roles: Later.Role): Set<ReloadItem> {
        fun usersOf(i: ReloadItem) = i.names.flatMap { users[it].orEmpty() }
        val found =
            items.filterTo(LinkedHashSet()) {
                it.later?.role in roles &&
                    (it.later?.role != Later.Role.CONTROLLER || usersOf(it).isEmpty())
            }
        val open = ArrayDeque(found)
        while (open.isNotEmpty()) for (name in open.removeFirst().later!!.calls) for (i in
            byName[name].orEmpty()) if (
            i.later?.role == Later.Role.FUNCTION &&
                i !in found &&
                usersOf(i).all { it in found && i.names.first() in it.later!!.calls }
        ) {
            found += i
            open += i
        }
        return found
    }

    /** What runs at once if somebody calls one of the [names]. */
    private fun calledBy(names: Set<String>): Set<ReloadItem> {
        val found = LinkedHashSet<ReloadItem>()
        val open = names.flatMapTo(ArrayDeque()) { byName[it].orEmpty() }
        while (open.isNotEmpty()) {
            val i = open.removeFirst()
            if (i.group == null && found.add(i))
                for (n in i.later?.calls.orEmpty()) byName[n]?.let(open::addAll)
        }
        return found
    }
}

/**
 * @param isInstalled false for code that only the update has. It starts anew with every edit.
 * @param keeps whether a start value of a file or an object stays in the running app
 * @param kept what a property with content remembers, unless it can get new content
 */
internal fun later(
    i: Item,
    isInstalled: Boolean,
    keeps: (Item) -> Boolean,
    kept: (IrProperty) -> Kept?,
): Later {
    val owner = i.owner.parentClassOrNull
    val property =
        (i.owner as? IrField)?.correspondingPropertySymbol?.owner
            ?: (i.fn as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
    val f = i.fn as? IrSimpleFunction
    val role =
        when {
            f != null -> f.role()
            i.fn != null -> Later.Role.OTHER
            owner?.isViewModel() == true -> Later.Role.VIEW_MODEL
            i.kind == "anon" && owner?.kind == ClassKind.OBJECT -> Later.Role.OBJECT
            keeps(i) -> Later.Role.VALUE
            else -> Later.Role.OTHER
        }
    val title =
        when {
            owner?.isCompanion == true && i.fn == null && property == null ->
                owner.parentClassOrNull?.name
            role == Later.Role.VIEW_MODEL || i.kind == "anon" -> owner?.name
            else -> property?.name ?: i.fn?.name ?: owner?.name
        }
    // Content that Compose has moved, for which nobody has a name.
    val isLambda = owner?.holdsMovedLambdas() == true || title?.isSpecial != false
    val content = property?.takeIf { i.fn == null && !isLambda }?.let(kept)?.uses.orEmpty()
    val code = Code((i.fn?.body ?: i.e) as? IrElement)
    fun Set<String>.forAll() = mapTo(LinkedHashSet(), Keys::forAll)
    return Later(
        role,
        if (isLambda) i.owner.outerFile()?.name.orEmpty() else title!!.asString(),
        code.calls.forAll(),
        code.others.forAll(),
        if (isInstalled) code.state.forAll() else emptySet(),
        if (isInstalled) content.forAll() else emptySet(),
        if (code.routes.isEmpty()) "" else sha(code.routes.sorted().joinToString("\n")),
    )
}

private fun IrSimpleFunction.role(): Later.Role =
    when {
        isComposable() || parentClassOrNull?.holdsMovedLambdas() == true -> Later.Role.OTHER
        parent is IrFile && name.asString() == "main" -> Later.Role.START
        parent is IrFile &&
            returnType.classOrNull?.owner?.kotlinFqName?.asString() ==
                "platform.UIKit.UIViewController" -> Later.Role.CONTROLLER
        // Whoever knows only the function that it overrides can call it at any time.
        overriddenSymbols.isNotEmpty() || isInsideCode() -> Later.Role.OTHER
        else -> Later.Role.FUNCTION
    }

private fun IrClass.isViewModel(): Boolean =
    superTypes
        .mapNotNull { it.classOrNull?.owner }
        .any { it.kotlinFqName.asString() == "androidx.lifecycle.ViewModel" || it.isViewModel() }

/** What a function does itself when somebody calls it, see [Later]. */
private class Code(root: IrElement?) {
    val calls = LinkedHashSet<String>()
    val state = LinkedHashSet<String>()
    val routes = ArrayList<String>()
    /** These run again, or somebody else decides when they run. */
    val others = LinkedHashSet<String>()

    init {
        root?.acceptVoid(Visitor())
        calls -= others
    }

    private inner class Visitor : IrVisitorVoid() {
        private var isAtOnce = true

        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        private fun later(element: IrElement) {
            val before = isAtOnce
            isAtOnce = false
            element.acceptChildrenVoid(this)
            isAtOnce = before
        }

        override fun visitFunctionExpression(expression: IrFunctionExpression) = later(expression)

        override fun visitFunction(declaration: IrFunction) = later(declaration)

        override fun visitClass(declaration: IrClass) = later(declaration)

        override fun visitLoop(loop: IrLoop) = later(loop)

        override fun visitMemberAccess(expression: IrMemberAccessExpression<*>) {
            val f = expression.symbol.owner as? IrFunction
            if (f != null) {
                val isCall = expression is IrFunctionAccessExpression
                (if (isCall && isAtOnce) calls else others).add("fn:" + Keys.fn(f))
            }
            super.visitMemberAccess(expression)
        }

        override fun visitCall(expression: IrCall) {
            val f = expression.symbol.owner
            if (f.isCache() && !expression.keepsOnlyValue())
                (expression.arguments.last() as? IrFunctionExpression)?.function?.body?.let {
                    state += Code(it).calls
                }
            // Not `navigate(route)`, which runs at every tap.
            val builder = f.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
            if (
                builder?.type?.classOrNull?.owner?.kotlinFqName?.asString() ==
                    "androidx.navigation.NavGraphBuilder"
            )
                expression.route()?.let(routes::add)
            super.visitCall(expression)
        }
    }
}

private fun IrCall.route(): String? {
    val n = symbol.owner.parameters.indexOfFirst { it.name.asString() == "route" }
    return (arguments.getOrNull(n) as? IrConst)?.value as? String
}
