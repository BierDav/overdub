@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.allOverridden
import at.quickme.overdub.compiler.codegen.isDefaultAccessor
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.real
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * The properties of files and objects that some code can read or write while it runs. Rather too
 * many: with everything in its lambdas, in all versions of an overridden member, and in what a
 * library can call on the objects that the code makes. If it gets a function from somewhere, such
 * as a variable or a list, it can be each one of the app.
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

    /** Every place where the app makes a function that a variable can keep. */
    private val functions: List<IrExpression> by lazy {
        val all = ArrayList<IrExpression>()
        g.appModule.acceptChildrenVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitExpression(expression: IrExpression) {
                    if (expression.makesFunction()) all.add(expression)
                    super.visitExpression(expression)
                }
            }
        )
        all
    }

    /** `Runnable { … }` counts as a version of `run`, for every function above it as well. */
    private val lambdas: Map<IrSimpleFunction, List<IrExpression>> by lazy {
        val all = HashMap<IrSimpleFunction, ArrayList<IrExpression>>()
        g.appModule.acceptChildrenVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitTypeOperator(expression: IrTypeOperatorCall) {
                    val c = expression.typeOperand.classOrNull?.owner
                    if (expression.operator == IrTypeOperator.SAM_CONVERSION && c != null)
                        for (f in c.functions) if (f.modality == Modality.ABSTRACT)
                            for (x in f.allOverridden() + f) all.getOrPut(x) { ArrayList() }
                                .add(expression.argument)
                    super.visitTypeOperator(expression)
                }
            }
        )
        all
    }

    private fun IrExpression.makesFunction() =
        this is IrFunctionExpression ||
            this is IrCallableReference<*> ||
            this is IrRichCallableReference<*>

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
        private val seen = HashSet<Any>()

        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

        override fun visitExpression(expression: IrExpression) {
            if (!knowsAll && expression.isFromSomewhere()) {
                knowsAll = true
                functions.forEach { it.acceptVoid(this) }
            }
            super.visitExpression(expression)
        }

        private var knowsAll = false

        /**
         * A function that this code has not made. What a local variable or a parameter holds comes
         * from an expression that counts itself.
         */
        private fun IrExpression.isFromSomewhere(): Boolean {
            if (!type.isFunctionTypeOrSubtype() && !type.isSuspendFunction()) return false
            return when (this) {
                is IrTypeOperatorCall ->
                    !argument.type.isFunctionTypeOrSubtype() && !argument.type.isSuspendFunction()
                is IrCall -> {
                    val f = symbol.owner.real()
                    val p = f.correspondingPropertySymbol?.owner
                    val isKnown =
                        p != null &&
                            !p.isVar &&
                            g.isApp(f) &&
                            f.isDefaultAccessor() &&
                            isStart(p.parent)
                    !isKnown
                }
                is IrGetField -> symbol.owner.correspondingPropertySymbol?.owner?.isVar != false
                else -> false
            }
        }

        private fun isStart(home: IrDeclarationParent) =
            home is IrFile || (home as? IrClass)?.kind == ClassKind.OBJECT

        override fun visitMemberAccess(expression: IrMemberAccessExpression<*>) {
            when (val owner = expression.symbol.owner) {
                is IrFunction -> function(owner)
                is IrProperty -> listOfNotNull(owner.getter, owner.setter).forEach(::function)
                else -> {}
            }
            val f = expression.symbol.owner as? IrFunction
            if (f != null && !g.isApp((f as? IrSimpleFunction)?.real() ?: f))
                for (a in expression.arguments) a?.type?.classOrNull?.owner?.let(::given)
            super.visitMemberAccess(expression)
        }

        /** A library gets an object of the type [c] and can call all its members. */
        private fun given(c: IrClass) {
            if (!seen.add(c.symbol)) return
            for (m in c.functions) allOf(m)
        }

        /** What a call of [f] can run instead. */
        private fun allOf(f: IrSimpleFunction) {
            versions[f]?.forEach(::function)
            lambdas[f]?.forEach { it.acceptVoid(this) }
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
            if (!seen.add(f)) return
            if (!g.isApp(f)) {
                (f as? IrSimpleFunction)?.let(::allOf)
                return
            }
            (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner?.let(::property)
            val home = f.parent
            if (home is IrFile) starts(home)
            else if (home is IrClass && (f is IrConstructor || home.kind == ClassKind.OBJECT))
                starts(home)
            for (p in f.parameters) p.defaultValue?.acceptVoid(this)
            f.body?.acceptVoid(this)
            (f as? IrSimpleFunction)?.let(::allOf)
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
