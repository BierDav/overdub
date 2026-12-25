@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.allOverridden
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.real
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * The properties of files and objects that some code can read or write while it runs. Rather too
 * many: with everything in its lambdas, in all versions of an overridden member, and in what a
 * library can call on the objects that the code makes.
 *
 * Other modules cannot name anything of this one, so they only count with what they get from here.
 */
internal class Reach(private val g: Gen) {
    /** All members of the app that override one, also over several classes. */
    val versions: Map<IrSimpleFunction, List<IrSimpleFunction>> by lazy {
        val all = HashMap<IrSimpleFunction, ArrayList<IrSimpleFunction>>()
        g.appModule.acceptChildrenVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    for (o in declaration.allOverridden()) all.getOrPut(o) { ArrayList() }
                        .add(declaration)
                    super.visitSimpleFunction(declaration)
                }
            }
        )
        all
    }

    private val memo = HashMap<IrDeclaration, Set<IrProperty>>()

    /** @param start a property with a start value, or an init block */
    fun of(start: IrDeclaration): Set<IrProperty> =
        memo.getOrPut(start) {
            // The start values around it are not a part of it.
            Visitor(start.parent)
                .also { v ->
                    if (start is IrProperty) start.backingField?.initializer?.acceptVoid(v)
                    else start.acceptChildrenVoid(v)
                }
                .found
        }

    private inner class Visitor(private val home: IrDeclarationParent) : IrVisitorVoid() {
        val found = HashSet<IrProperty>()
        private val seen = HashSet<IrElement>()

        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitMemberAccess(expression: IrMemberAccessExpression<*>) {
            when (val owner = expression.symbol.owner) {
                is IrFunction -> function(owner)
                is IrProperty -> listOfNotNull(owner.getter, owner.setter).forEach(::function)
                else -> {}
            }
            super.visitMemberAccess(expression)
        }

        override fun visitFieldAccess(expression: IrFieldAccessExpression) {
            expression.symbol.owner.correspondingPropertySymbol?.owner?.let(::property)
            super.visitFieldAccess(expression)
        }

        override fun visitGetObjectValue(expression: IrGetObjectValue) {
            starts(expression.symbol.owner)
        }

        override fun visitGetEnumValue(expression: IrGetEnumValue) {
            starts(expression.symbol.owner.parentAsClass)
        }

        private fun function(it: IrFunction) {
            val f = (it as? IrSimpleFunction)?.real() ?: it
            if (!g.isApp(f) || !seen.add(f)) return
            (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner?.let(::property)
            val home = f.parent
            if (home is IrFile) starts(home)
            else if (home is IrClass && (f is IrConstructor || home.kind == ClassKind.OBJECT))
                starts(home)
            for (p in f.parameters) p.defaultValue?.acceptVoid(this)
            f.body?.acceptVoid(this)
            versions[f]?.forEach(::function)
        }

        private fun property(p: IrProperty) {
            if (!g.isApp(p) || !seen.add(p)) return
            val home = p.parent
            if (home is IrFile) starts(home)
            else if (home is IrClass && home.kind == ClassKind.OBJECT) starts(home) else return
            found.add(p)
            // It can hold a lambda or an object that somebody calls.
            p.backingField?.initializer?.acceptVoid(this)
        }

        /** The first use of a file, an object or a class runs its start values. */
        private fun starts(x: IrDeclarationContainer) {
            if (x is IrClass && !g.isApp(x) || !seen.add(x)) return
            if (x !== home)
                for (d in x.declarations) when (d) {
                    is IrProperty -> d.backingField?.initializer?.acceptVoid(this)
                    is IrField -> d.initializer?.acceptVoid(this)
                    is IrAnonymousInitializer -> d.body.acceptVoid(this)
                    else -> {}
                }
            if (x !is IrClass) return
            x.outerFile()?.let(::starts)
            for (t in x.superTypes) t.classOrNull?.owner?.let(::starts)
            for (m in x.functions + x.properties.flatMap { listOfNotNull(it.getter, it.setter) }) {
                val isForLibraries = m.allOverridden().any { !g.isApp(it) }
                if (isForLibraries && !m.isFakeOverride) function(m)
            }
        }
    }
}
