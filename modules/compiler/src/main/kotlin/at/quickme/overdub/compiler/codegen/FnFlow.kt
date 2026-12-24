// Control flow: conditions, jumps, try and loops.
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.op.Op
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

// ---- conditions
internal fun FnGen.cond(e: IrExpression, t: Label, sense: Boolean) {
    if (e is IrConst) {
        if ((e.value == true) == sense) jmp(t)
        return
    }
    if (e is IrWhen && e.origin == IrStatementOrigin.ANDAND) {
        val a = e.branches[0].condition
        val b = e.branches[0].result
        if (sense) {
            val sk = Label()
            scoped { cond(a, sk, false) }
            scoped { cond(b, t, true) }
            mark(sk)
        } else {
            scoped { cond(a, t, false) }
            scoped { cond(b, t, false) }
        }
        return
    }
    if (e is IrWhen && e.origin == IrStatementOrigin.OROR) {
        val a = e.branches[0].condition
        val b = e.branches[1].result
        if (sense) {
            scoped { cond(a, t, true) }
            scoped { cond(b, t, true) }
        } else {
            val sk = Label()
            scoped { cond(a, sk, true) }
            scoped { cond(b, t, false) }
            mark(sk)
        }
        return
    }
    if (e is IrCall) {
        val fn = e.symbol.owner
        val n = fn.name.asString()
        val a = e.arguments
        if (n == "not" && a.size == 1 && a[0]!!.type.isBoolean()) {
            cond(a[0]!!, t, !sense)
            return
        }
        if (fn.isBuiltin()) {
            if (n == "EQEQ" || n == "EQEQEQ" || n == "ieee754equals") {
                val x = a[0]!!
                val y = a[1]!!
                if (y is IrConst && y.value == null) {
                    val m = top
                    val r = tmp()
                    evTo(x, r, 0)
                    jmp(t, if (sense) Op.JNUL else Op.JNN, r)
                    top = m
                    return
                }
                val kx = kindOf(x.type)
                val ky = kindOf(y.type)
                if (kx in 1..6 && kx == ky) {
                    if (y is IrConst && kx != 6) {
                        val r = ev(x)
                        jmp(t, if (sense) Op.JEQI else Op.JNEI, r, ci(y))
                        return
                    }
                    val r = pair(x, y, kx, kx)
                    jmp(t, if (sense) Op.JEQ else Op.JNE, r.first, r.second)
                    return
                }
            }
            val rel =
                when (n) {
                    "less" -> 0
                    "lessOrEqual" -> 1
                    "greater" -> 2
                    "greaterOrEqual" -> 3
                    else -> -1
                }
            if (rel >= 0 && kindOf(a[0]!!.type) in 2..6) {
                val r = compared(e, 6)
                // greater(a,b) = less(b,a); negation of < is >=
                val x = r.first
                val y = r.second
                when (if (sense) rel else 3 - rel) {
                    0 -> jmp(t, Op.JLT, x, y)
                    1 -> jmp(t, Op.JLE, x, y)
                    2 -> jmp(t, Op.JLT, y, x)
                    3 -> jmp(t, Op.JLE, y, x)
                }
                return
            }
        }
    }
    val m = top
    val r = tmp()
    evTo(e, r, 1)
    jmp(t, if (sense) Op.JNZ else Op.JZ, r)
    top = m
}

// ---- jumps, try
private fun FnGen.unwindJump(depth: Int, j: () -> Unit) {
    if (tries.size == depth) {
        j()
        return
    }
    val saved = ArrayList(tries)
    for (i in saved.size - 1 downTo depth) {
        val c = saved[i]
        closeSeg(c)
        while (tries.size > i) tries.removeAt(tries.size - 1)
        val v = vars
        c.finally?.invoke()
        vars = v
    }
    j()
    tries = saved
    for (i in depth until tries.size) openSeg(tries[i])
}

private fun FnGen.closeSeg(c: TryCtx) {
    if (c.open >= 0) {
        if (f.n > c.open) c.segs.add(intArrayOf(c.open, f.n))
        c.open = -1
    }
    if (c.fopen >= 0) {
        if (f.n > c.fopen) c.fsegs.add(intArrayOf(c.fopen, f.n))
        c.fopen = -1
    }
}

private fun FnGen.openSeg(c: TryCtx) {
    if (c.wantOpen) c.open = f.n
    c.fopen = f.n
}

internal fun FnGen.doReturn(e: IrReturn) {
    val t = targets[e.returnTargetSymbol]
    val own = (node as? IrFunction)?.symbol === e.returnTargetSymbol
    if (t != null) {
        if (t.dst >= 0) evTo(e.value, t.dst, t.k) else effect(e.value)
        unwindJump(t.depth) { jmp(t.label) }
        return
    }
    if (own) {
        if (ctorOf != null) {
            effect(e.value)
            unwindJump(0) { emit(Op.RTO, thisReg) }
            return
        }
        if (e.value.type.isUnit() && f.ret == 0) {
            val v = e.value
            if (v !is IrGetValue) {
                effect(v)
                unwindJump(0) { emit(Op.RTU) }
                return
            }
        }
        val r = tmp()
        evTo(e.value, r, f.ret)
        if (!e.value.type.isNothing()) unwindJump(0) { emit(if (f.ret == 0) Op.RTO else Op.RTP, r) }
        return
    }
    // non-local: throw a token that the owner function catches
    val o = owner(e.returnTargetSymbol) ?: no("return target not found")
    val nt = o.first.nt(e.returnTargetSymbol, o.second)
    val r = tmp()
    evTo(e.value, r, 0)
    val tok = (lookup(Token(o.first.node)) as Loc).reg
    emit(Op.RSO, tok, r)
    emit(Op.THN, tok, nt)
}

private fun FnGen.owner(s: IrSymbol): Pair<FnGen, Target?>? {
    var p = parent
    while (p != null) {
        p.targets[s]?.let {
            return p!! to it
        }
        if ((p.node as? IrFunction)?.symbol === s) return p to null
        p = p.parent
    }
    return null
}

private fun FnGen.nt(s: Any, t: Target?): Int =
    nts.getOrPut(s) {
            if (t == null) NT(nts.size, Label(), Int.MAX_VALUE, 0, 0)
            else NT(nts.size, t.label, t.dst, t.k, t.depth)
        }
        .id

internal fun FnGen.jumpLoop(l: IrLoop, brk: Boolean) {
    val t = loops[l]
    if (t != null) {
        unwindJump(t.depth) { jmp(if (brk) t.brk else t.cont) }
        return
    }
    var p = parent
    while (p != null && p.loops[l] == null) p = p.parent
    val o = p ?: no("loop not found")
    val lt = o.loops[l]!!
    val id =
        o.nts
            .getOrPut(l to brk) {
                NT(o.nts.size, if (brk) lt.brk else lt.cont, -1, 0, lt.depth)
            }
            .id
    val tok = (lookup(Token(o.node)) as Loc).reg
    emit(Op.THN, tok, id)
}

internal fun FnGen.tryExpr(e: IrTry, d: Int, k: Int) {
    val fin = e.finallyExpression
    val res = if (d >= 0) tmp() else -1
    val end = Label()
    val m = top
    val tv = vars
    val tT = curT
    val tI = curInst
    val c =
        TryCtx(
            if (fin == null) null
            else {
                {
                    val mm = top
                    val v = LinkedHashMap(vars)
                    val sT = curT
                    val sI = curInst
                    vars = LinkedHashMap(tv)
                    curT = tT
                    curInst = tI
                    effect(fin)
                    vars = v
                    curT = sT
                    curInst = sI
                    top = mm
                }
            }
        )
    c.wantOpen = true
    tries.add(c)
    openSeg(c)
    if (d >= 0) evTo(e.tryResult, res, k) else effect(e.tryResult)
    fun leave(cur: TryCtx) {
        closeSeg(cur)
        tries.remove(cur)
        cur.finally?.invoke()
        tries.add(cur)
    }
    leave(c)
    jmp(end)
    val catchSegs = c.segs.toList()
    c.wantOpen = false
    if (e.catches.isNotEmpty()) {
        val h = f.n
        val ex = tmp()
        for (s in catchSegs) f.handlers.add(intArrayOf(s[0], s[1], h, ex))
        c.fopen = f.n
        emit(Op.GRD, ex)
        forgetLeaving()
        for (x in e.catches) {
            val next = Label()
            val p = x.catchParameter
            val mm = top
            if (p.type.classOrNull?.owner?.kotlinFqName?.asString() != "kotlin.Throwable") {
                val b = tmp()
                isType(ex, p.type, b)
                jmp(next, Op.JZ, b)
            }
            if (p.symbol in g.an.refs) {
                val r = tmp()
                emit(Op.NREF, r)
                emit(Op.RSO, r, ex)
                vars[p.symbol] = Loc(r, 0, true)
            } else {
                val r = tmp()
                emit(Op.MOVO, r, ex)
                vars[p.symbol] = Loc(r, 0, false)
            }
            if (d >= 0) evTo(x.result, res, k) else effect(x.result)
            closeSeg(c)
            tries.remove(c)
            c.finally?.invoke()
            tries.add(c)
            jmp(end)
            c.fopen = f.n
            mark(next)
            top = mm
        }
        emit(Op.THR, ex)
        closeSeg(c)
    }
    tries.remove(c)
    if (fin != null) {
        val h = f.n
        val ex = tmp()
        for (s in c.fsegs) f.handlers.add(intArrayOf(s[0], s[1], h, ex))
        c.finally!!()
        emit(Op.THR, ex)
    }
    mark(end)
    top = m
    if (d >= 0) conv(res, k, d, k)
}

/**
 * Another exception, such as one from a `finally`, has taken the place of a return or jump out of a
 * lambda. The code after the `try` must not go on with that jump.
 */
private fun FnGen.forgetLeaving() {
    val tokens = vars.filterKeys { it is Token }.values
    if (tokens.isEmpty()) return
    val none = tmp()
    emit(Op.LDI, none, 0)
    for (l in tokens) emit(Op.RSP, (l as Loc).reg, none)
}

internal const val LEAVES_FINALLY =
    "an inline function with a return or jump in `finally`, which can only be copied to its callers"

/**
 * Whether a `finally` in this function can end in a return or jump. In an inline function that
 * takes the place of a return in the lambda. A call of the function does not know which of them
 * won.
 */
internal fun IrFunction.leavesFinally(): Boolean {
    var found = false
    val inside = ArrayList<Any>()
    body?.acceptVoid(
        object : IrVisitorVoid() {
            private var depth = 0

            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunction(declaration: IrFunction) {
                inside.add(declaration.symbol)
                super.visitFunction(declaration)
            }

            override fun visitLoop(loop: IrLoop) {
                if (depth > 0) inside.add(loop)
                super.visitLoop(loop)
            }

            override fun visitTry(aTry: IrTry) {
                aTry.tryResult.acceptVoid(this)
                aTry.catches.forEach { it.acceptVoid(this) }
                depth++
                aTry.finallyExpression?.acceptVoid(this)
                depth--
            }

            override fun visitReturn(expression: IrReturn) {
                if (depth > 0 && expression.returnTargetSymbol !in inside) found = true
                super.visitReturn(expression)
            }

            override fun visitBreakContinue(jump: IrBreakContinue) {
                if (depth > 0 && jump.loop !in inside) found = true
            }
        }
    )
    return found
}

// ---- for loops over ranges and arrays without iterator objects
internal fun FnGen.forLoop(e: IrContainerExpression): Boolean {
    if (e.statements.size != 2) return false
    val it = e.statements[0] as? IrVariable ?: return false
    val wl = e.statements[1] as? IrWhileLoop ?: return false
    val ic = it.initializer as? IrCall ?: return false
    if (ic.symbol.owner.name.asString() != "iterator") return false
    val rg = ic.arguments[0] as? IrCall
    val body = wl.body as? IrContainerExpression ?: return false
    val lv = body.statements.firstOrNull() as? IrVariable ?: return false
    val nx = lv.initializer
    if (nx !is IrCall || !nx.symbol.owner.name.asString().startsWith("next")) return false
    if (it.symbol in g.an.refs) return false
    val src = ic.arguments[0]!!
    val arrK =
        src.type.classOrNull?.owner?.kotlinFqName?.asString()?.let { n ->
            if (n == "kotlin.Array") 0
            else if (n.startsWith("kotlin.") && n.endsWith("Array") && !n.startsWith("kotlin.U"))
                primElem(n.substring(7))?.let { kindOf(it) }
            else null
        }
    val m = top
    val k = kindOf(lv.type)
    val cont = Label()
    val brk = Label()
    val head = Label()
    fun bodyWith(v: Int, vk: Int) {
        val mm = top
        if (lv.symbol in g.an.refs) {
            val r = tmp()
            emit(Op.NREF, r)
            val t = tmp()
            conv(v, vk, t, k)
            emit(if (k == 0) Op.RSO else Op.RSP, r, t)
            vars[lv.symbol] = Loc(r, k, true)
        } else {
            val r = tmp()
            conv(v, vk, r, k)
            vars[lv.symbol] = Loc(r, k, false)
        }
        for (s in body.statements.drop(1)) stmt(s)
        top = mm
    }
    loops[wl] = LoopT(brk, cont, tries.size)
    if (arrK != null) {
        val a = tmp()
        evTo(src, a, 0)
        val n = tmp()
        emit(Op.ALN, n, a)
        val i = tmp()
        emit(Op.LDI, i, 0)
        mark(head)
        jmp(brk, Op.JLE, n, i)
        val v = tmp()
        when (arrK) {
            0 -> emit(Op.AGO, v, a, i)
            5 -> emit(Op.AGI, v, a, i)
            else -> emit(Op.AGT, v, a, i, arrK)
        }
        bodyWith(v, arrK)
        mark(cont)
        emit(Op.ADDI, i, i, 1)
        jmp(head)
        mark(brk)
        top = m
        return true
    }
    if (rg == null) return false
    val rn = rg.symbol.owner.name.asString()
    val rp = rg.symbol.owner.kotlinFqName.asString()
    if (k !in 4..6) return false
    if (rn == "<get-indices>" && rp.startsWith("kotlin.") && rg.arguments.size == 1) {
        val s = tmp()
        val st = rg.arguments[0]!!
        val sn = st.type.classOrNull?.owner?.kotlinFqName?.asString() ?: return false
        if (!sn.endsWith("Array") || sn.startsWith("kotlin.U")) return false
        evTo(st, s, 0)
        val n = tmp()
        emit(Op.ALN, n, s)
        val i = tmp()
        emit(Op.LDI, i, 0)
        mark(head)
        jmp(brk, Op.JLE, n, i)
        bodyWith(i, 5)
        mark(cont)
        emit(Op.ADDI, i, i, 1)
        jmp(head)
        mark(brk)
        top = m
        return true
    }
    if (
        rn !in setOf("rangeTo", "until", "rangeUntil", "downTo") ||
            rg.arguments.size != 2 ||
            !rp.startsWith("kotlin.")
    )
        return false
    if (rg.arguments.any { kindOf(it!!.type) != k }) return false
    val i = tmp()
    evTo(rg.arguments[0]!!, i, k)
    val h = tmp()
    evTo(rg.arguments[1]!!, h, k)
    val down = rn == "downTo"
    val excl = rn == "until" || rn == "rangeUntil"
    if (excl) jmp(brk, Op.JLE, h, i)
    else if (down) jmp(brk, Op.JLT, i, h) else jmp(brk, Op.JLT, h, i)
    val one = tmp()
    emit(Op.LDI, one, if (down) -1 else 1)
    mark(head)
    bodyWith(i, k)
    mark(cont)
    if (!excl) jmp(brk, Op.JEQ, i, h)
    emit(Op.LADD, i, i, one)
    if (excl) jmp(head, Op.JLT, i, h) else jmp(head)
    mark(brk)
    top = m
    return true
}
