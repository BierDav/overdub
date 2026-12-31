@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.codegen

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/** Marks "this function can be left from inside a nested lambda". */
data class Token(val owner: Any)

/**
 * Free variables of nested functions and local classes, and which captured variables need a Ref
 * cell.
 */
class Analysis(val gen: Gen) {
    val free = LinkedHashMap<Any, LinkedHashSet<Any>>()
    val refs = LinkedHashSet<Any>()
    val nlrNodes = LinkedHashSet<Any>()
    val inlinedLambdas = LinkedHashSet<IrFunction>()
    private val nodeParent = LinkedHashMap<Any, Any?>()
    private val declIn = LinkedHashMap<Any, Any>()
    private val deps = LinkedHashMap<Any, LinkedHashSet<Any>>()
    private val captured = LinkedHashSet<Any>()
    private val assigned = LinkedHashSet<Any>()
    private val roots = LinkedHashSet<Any>()
    private val fnNode =
        LinkedHashMap<IrFunction, Any>() // inlined lambdas live in the node of their user

    fun root(
        node: Any,
        e: IrElement,
        extraDecl: List<IrValueDeclaration> = emptyList(),
        also: List<IrElement> = emptyList(),
    ) {
        // a constructor may already be here because of its default arguments, without [also]
        if (!roots.add(node) && also.isEmpty()) return
        nodeParent[node] = null
        free.getOrPut(node) { LinkedHashSet() }
        for (d in extraDecl) declIn[d.symbol] = node
        if (node is IrFunction) fnNode[node] = node
        V(node).let { v ->
            if (e is IrFunction || e is IrClass) v.children(e) else e.accept(v, null)
            for (x in also) x.accept(v, null)
        }
        fix()
    }

    private fun inside(n: Any?, anc: Any): Boolean {
        var x = n
        while (x != null) {
            if (x === anc) return true
            x = nodeParent[x]
        }
        return false
    }

    private fun use(node: Any, s: Any) {
        val d = declIn[s]
        var n: Any? = node
        if (d === n) return
        while (n != null && n !== d) {
            free.getOrPut(n) { LinkedHashSet() }.add(s)
            n = nodeParent[n]
        }
        captured.add(s)
    }

    private fun fix() {
        var ch = true
        while (ch) {
            ch = false
            for ((n, ds) in deps) for (d in ds) {
                val f = free[d] ?: continue
                for (s in f.toList()) {
                    var q: Any? = n
                    while (q != null && !inside(declIn[s], q)) {
                        if (free.getOrPut(q) { LinkedHashSet() }.add(s)) {
                            ch = true
                            captured.add(s)
                        }
                        q = nodeParent[q]
                    }
                }
            }
        }
        for (s in captured) if (s in assigned) refs.add(s)
    }

    private inner class V(val node: Any) : IrVisitorVoid() {
        fun children(e: IrElement) {
            when (e) {
                is IrFunction -> {
                    for (p in e.parameters) declIn.getOrPut(p.symbol) { node }
                }
                is IrClass -> {
                    e.thisReceiver?.let { declIn[it.symbol] = node }
                    for (c in e.constructors) for (p in c.parameters) declIn[p.symbol] = node
                }
                else -> {}
            }
            e.acceptChildrenVoid(this)
        }

        override fun visitElement(element: IrElement) {
            element.acceptChildrenVoid(this)
        }

        override fun visitVariable(declaration: IrVariable) {
            declIn[declaration.symbol] = node
            if (declaration.initializer == null) assigned.add(declaration.symbol)
            super.visitVariable(declaration)
        }

        override fun visitGetValue(expression: IrGetValue) {
            use(node, expression.symbol)
        }

        override fun visitSetValue(expression: IrSetValue) {
            assigned.add(expression.symbol)
            use(node, expression.symbol)
            super.visitSetValue(expression)
        }

        override fun visitFunction(declaration: IrFunction) {
            sub(declaration)
        }

        private fun sub(f: IrFunction) {
            nodeParent[f] = node
            fnNode[f] = f
            free.getOrPut(f) { LinkedHashSet() }
            V(f).children(f)
        }

        override fun visitFunctionExpression(expression: IrFunctionExpression) {
            val f = expression.function
            if (f in inlinedLambdas) {
                fnNode[f] = node
                for (p in f.parameters) declIn[p.symbol] = node
                f.acceptChildrenVoid(this)
            } else sub(f)
        }

        override fun visitClass(declaration: IrClass) {
            nodeParent[declaration] = node
            free.getOrPut(declaration) { LinkedHashSet() }
            val v = V(declaration)
            v.children(declaration)
            for (s in declaration.superTypes) s.classOrNull?.owner?.let {
                if (it.isInsideCode()) deps.getOrPut(declaration) { LinkedHashSet() }.add(it)
            }
            var o = declaration
            while (o.isInner) {
                val p = o.parent as? IrClass ?: break
                free.getOrPut(declaration) { LinkedHashSet() }
                o = p
            }
        }

        private fun dep(d: Any) {
            deps.getOrPut(node) { LinkedHashSet() }.add(d)
        }

        override fun visitCall(expression: IrCall) {
            val t = gen.inlineTarget(expression)
            if (t != null)
                for (i in t.parameters.indices) (expression.arguments.getOrNull(i)
                        as? IrFunctionExpression)
                    ?.let { if (gen.inlinableParam(t, i)) inlinedLambdas.add(it.function) }
            fnRef(expression.symbol.owner)
            defaults(expression.symbol.owner, expression)
            super.visitCall(expression)
        }

        private fun fnRef(f: IrFunction) {
            if (f.isLocalFn()) dep(f)
        }

        private fun defaults(f: IrFunction, e: IrFunctionAccessExpression) {
            if (gen.isApp(f))
                for (i in f.parameters.indices) if (e.arguments.getOrNull(i) == null)
                    gen.defaultOwner(f, i)?.let { owner ->
                        if (owner.isInsideCode()) dep(owner)
                        else if (gen.isApp(owner) && gen.rootsForDefaults.add(owner))
                            gen.analyzeLater(owner)
                    }
        }

        override fun visitFunctionReference(expression: IrFunctionReference) {
            fnRef(expression.symbol.owner)
            (expression.symbol.owner as? IrConstructor)?.let {
                val c = it.parentAsClass
                if (c.isInsideCode()) dep(c)
            }
            super.visitFunctionReference(expression)
        }

        override fun visitConstructorCall(expression: IrConstructorCall) {
            val c = expression.symbol.owner.parentAsClass
            if (c.isInsideCode()) dep(c)
            defaults(expression.symbol.owner, expression)
            super.visitConstructorCall(expression)
        }

        override fun visitReturn(expression: IrReturn) {
            val t = expression.returnTargetSymbol.owner
            if (t is IrFunction) {
                val n = fnNode[t]
                if (n != null && n !== node) {
                    val k = Token(n)
                    declIn[k] = n
                    nlrNodes.add(n)
                    use(node, k)
                }
            }
            super.visitReturn(expression)
        }

        override fun visitWhileLoop(loop: IrWhileLoop) {
            declIn[loop] = node
            super.visitWhileLoop(loop)
        }

        override fun visitDoWhileLoop(loop: IrDoWhileLoop) {
            declIn[loop] = node
            super.visitDoWhileLoop(loop)
        }

        override fun visitBreakContinue(jump: IrBreakContinue) {
            val n = declIn[jump.loop]
            if (n != null && n !== node) {
                val k = Token(n)
                declIn[k] = n
                nlrNodes.add(n)
                use(node, k)
            }
            super.visitBreakContinue(jump)
        }
    }
}
