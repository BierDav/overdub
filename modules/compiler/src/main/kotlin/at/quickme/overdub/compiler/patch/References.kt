package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.Keys
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.isInlineParameter
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * The functions and properties that [code] makes an object for, as in `bus.add(this::onEvent)`. Not
 * those that an inline function calls right there, because nobody can compare them.
 */
internal fun references(code: IrElement): Set<String> {
    val r = LinkedHashSet<String>()
    fun add(d: IrDeclaration?) {
        when (d) {
            is IrFunction -> r.add(Keys.forAll(Keys.fn(d)))
            is IrProperty -> r.add(Keys.forAll("prop " + Keys.prop(d)))
            else -> {}
        }
    }
    code.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunctionReference(expression: IrFunctionReference) {
                add(expression.symbol.owner)
                super.visitFunctionReference(expression)
            }

            override fun visitPropertyReference(expression: IrPropertyReference) {
                add(expression.symbol.owner)
                super.visitPropertyReference(expression)
            }

            override fun visitRichFunctionReference(expression: IrRichFunctionReference) {
                add(expression.reflectionTargetSymbol?.owner as? IrDeclaration)
                super.visitRichFunctionReference(expression)
            }

            override fun visitRichPropertyReference(expression: IrRichPropertyReference) {
                add(expression.reflectionTargetSymbol?.owner as? IrDeclaration)
                super.visitRichPropertyReference(expression)
            }

            override fun visitCall(expression: IrCall) {
                val f = expression.symbol.owner
                if (!f.isInline) return super.visitCall(expression)
                for ((i, x) in expression.arguments.withIndex()) {
                    val isReference = x is IrFunctionReference || x is IrRichFunctionReference
                    if (isReference && f.parameters[i].isInlineParameter())
                        x.acceptChildrenVoid(this)
                    else x?.acceptVoid(this)
                }
            }
        }
    )
    return r
}

/**
 * Those of [native] that share a reference with the update, directly or through each other.
 *
 * @param inUpdate the references that the update has
 */
internal fun <T> sameReferences(
    inUpdate: Collection<String>,
    native: List<T>,
    referencesOf: (T) -> Set<String>,
): List<T> {
    val users = HashMap<String, MutableList<T>>()
    for (x in native) for (r in referencesOf(x)) users.getOrPut(r, ::ArrayList).add(x)
    val found = LinkedHashSet<T>()
    val open = ArrayDeque(inUpdate)
    while (open.isNotEmpty()) {
        for (x in users.remove(open.removeFirst()).orEmpty()) if (found.add(x))
            open += referencesOf(x)
    }
    return found.toList()
}
