package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.Keys
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.parents
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * A reference such as `this::onEvent`. One that an update creates is not equal to one that the
 * installed app creates.
 *
 * @param key of the function or property, the same in all code
 * @param place as "File.kt:12"
 * @param isCompared whether it goes to something like `remove` or `==`, which looks for an equal one
 */
internal class Reference(
    val key: String,
    val name: String,
    val place: String,
    val isCompared: Boolean,
)

/** @param of the declaration that [code] belongs to */
private fun references(code: IrElement, of: IrDeclaration): List<Reference> {
    val file = of.fileOrNull ?: return emptyList()
    val r = ArrayList<Reference>()
    var compared = 0
    fun add(x: IrElement, d: IrDeclaration?) {
        val (key, name) =
            when (d) {
                is IrFunction -> Keys.fn(d) to d.name
                is IrProperty -> "prop " + Keys.prop(d) to d.name
                else -> return
            }
        val line = file.fileEntry.getLineNumber(x.startOffset) + 1
        val place = "${file.fileEntry.name.substringAfterLast('/')}:$line"
        r += Reference(key, name.asString(), place, compared > 0)
    }
    code.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitCallableReference(expression: IrCallableReference<*>) {
                // `by` has one, too, but only the delegate gets it
                if (expression.origin != IrStatementOrigin.PROPERTY_REFERENCE_FOR_DELEGATE)
                    add(expression, expression.symbol.owner as? IrDeclaration)
                super.visitCallableReference(expression)
            }

            override fun visitRichFunctionReference(expression: IrRichFunctionReference) {
                add(expression, expression.reflectionTargetSymbol?.owner as? IrDeclaration)
                super.visitRichFunctionReference(expression)
            }

            override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                val compares = COMPARES.matches(expression.symbol.owner.name.asString())
                if (compares) compared++
                super.visitFunctionAccess(expression)
                if (compares) compared--
            }
        }
    )
    return r
}

/** Names of functions that look for an equal object. */
private val COMPARES =
    Regex(
        "(remove|unregister|unsubscribe|unlisten|detach|cancel|delete|clear|minus|contains|indexOf|equals|EQEQ|off(?![a-z])).*"
    )

private fun references(items: Collection<Item>) =
    items.flatMap { references(checkNotNull(it.fn ?: it.e), it.owner) }

/**
 * What to say about references that are both in the update and in code that it does not change. The
 * first list is for those where something compares them, the second one for the rest.
 *
 * @param inUpdate changed and new code
 * @param classes those that exist only in the update
 */
internal fun unequalReferences(
    inUpdate: List<Item>,
    classes: Set<IrClass>,
    all: List<Item>,
): Pair<List<String>, List<String>> {
    val known = inUpdate.toHashSet()
    val rest = all.filter { it !in known && it.owner.parents.none { p -> p in classes } }
    val unchanged = references(rest).groupBy { it.key }
    val pairs =
        (references(inUpdate) + classes.flatMap { references(it, it) })
            .distinctBy { it.key to it.place }
            .mapNotNull { r ->
                val same = unchanged[r.key] ?: return@mapNotNull null
                r to (same.firstOrNull { it.isCompared } ?: same.first())
            }
    fun text(r: Reference, other: Reference) =
        "${r.place}: the reference to ${r.name} is not equal to the one at ${other.place}, which the update does not change"
    val (compared, others) = pairs.partition { (r, other) -> r.isCompared || other.isCompared }
    return compared.map { (r, other) ->
        text(r, other) +
            ". So a listener can stay registered, for example. Change both functions in the same update"
    } to others.map { (r, other) -> text(r, other) }
}
