// Operators: operands, comparisons and arithmetic.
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

internal fun ci(c: IrConst): Int =
    when (val v = c.value) {
        is Boolean -> if (v) 1 else 0
        is Char -> v.code
        else -> (v as Number).toInt()
    }

internal fun IrFunction.isBuiltin() =
    (parent as? IrPackageFragment)?.packageFqName?.asString() == "kotlin.internal.ir"

/** Evaluates two operands, protects the first against assignments in the second. */
internal fun FnGen.pair(
    a: IrExpression,
    b: IrExpression,
    ka: Int,
    kb: Int,
    boxA: Int = ka,
    boxB: Int = kb,
): Pair<Int, Int> {
    val x = operand(a, ka, if (b is IrConst || b is IrGetValue) null else b, boxA)
    return x to operand(b, kb, null, boxB)
}

/** Operands of a comparison, which works on Long for all integers. */
internal fun FnGen.compared(e: IrCall, k: Int) =
    e.symbol.owner.parameters.let { ps ->
        pair(
            e.arguments[0]!!,
            e.arguments[1]!!,
            k,
            k,
            kindOf(ps[0].type).let { if (it == 0) k else it },
            kindOf(ps[1].type).let { if (it == 0) k else it },
        )
    }

/**
 * [box]: what is in the box if [e] is one, for example a smart cast from `Int?` that is compared as
 * Long.
 */
private fun FnGen.operand(e: IrExpression, k: Int, after: IrExpression?, box: Int = k): Int {
    val ek = kindOf(e.type)
    if (ek == 0 && k == 6 && box in 2..5) {
        val t = tmp()
        evTo(e, t, box)
        return t
    }
    if (
        ek == 0 && k != 0 ||
            k == 0 && ek != 0 ||
            e is IrContainerExpression ||
            e is IrWhen ||
            e is IrTry
    ) {
        val t = tmp()
        if (ek != 0 && ek != k) {
            evTo(e, t, ek)
            val u = tmp()
            conv(t, ek, u, k)
            return u
        }
        evTo(e, t, k)
        return t
    }
    val r = ev(e)
    if (ek != k && !(ek <= 5 && k == 6) && !(ek <= 5 && k == 5)) {
        val t = tmp()
        conv(r, ek, t, k)
        return t
    }
    var x: IrExpression = e
    while (x is IrTypeOperatorCall && x.operator == IrTypeOperator.IMPLICIT_CAST) x = x.argument
    if (x is IrGetValue && after != null && sets(after, x.symbol)) {
        val t = tmp()
        conv(r, k, t, k)
        return t
    }
    return r
}

private fun sets(e: IrExpression, s: IrValueSymbol): Boolean {
    var h = false
    e.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!h) element.acceptChildrenVoid(this)
            }

            override fun visitSetValue(expression: IrSetValue) {
                if (expression.symbol === s) h = true else super.visitSetValue(expression)
            }
        }
    )
    return h
}

internal fun FnGen.builtin(n: String, e: IrCall, w: Int): Pair<Int, Int>? {
    val a = e.arguments
    when (n) {
        "CHECK_NOT_NULL" -> {
            val t = tmp()
            evTo(a[0]!!, t, 0)
            emit(Op.NPE, t)
            return t to 0
        }
        "noWhenBranchMatchedException" -> {
            emitErr(0, null)
            return tmp() to 0
        }
        "illegalArgumentException" -> {
            val c = a[0] as? IrConst
            emitErr(3, c?.value?.toString())
            return tmp() to 0
        }
        "dataClassArrayMemberToString",
        "dataClassArrayMemberHashCode" -> {
            val b = tmp()
            evTo(a[0]!!, b, 0)
            val h = n.endsWith("HashCode")
            native(rtn(if (h) "arrHash" else "arrString"), b)
            return b to if (h) 5 else 0
        }
        "THROW_CCE" -> {
            emitErr(4, "cast")
            return tmp() to 0
        }
        "THROW_ISE" -> {
            emitErr(4, null)
            return tmp() to 0
        }
        "EQEQEQ" -> {
            val kx = kindOf(a[0]!!.type)
            if (kx != 0 && kx == kindOf(a[1]!!.type) && kx < 7) {
                val p = pair(a[0]!!, a[1]!!, kx, kx)
                val r = d(w)
                emit(Op.EQ, r, p.first, p.second)
                return r to 1
            }
            if (kx >= 7 && kx == kindOf(a[1]!!.type)) {
                val p = pair(a[0]!!, a[1]!!, kx, kx)
                val r = d(w)
                emit(if (kx == 7) Op.FEQ else Op.DEQ, r, p.first, p.second)
                return r to 1
            }
            val p = pair(a[0]!!, a[1]!!, 0, 0)
            val r = d(w)
            emit(if (kx != 0) Op.EQO else Op.EQR, r, p.first, p.second)
            return r to 1
        }
        "EQEQ",
        "ieee754equals" -> {
            val kx = kindOf(a[0]!!.type)
            val ky = kindOf(a[1]!!.type)
            val r: Int
            if (kx in 1..6 && kx == ky) {
                val p = pair(a[0]!!, a[1]!!, kx, kx)
                r = d(w)
                emit(Op.EQ, r, p.first, p.second)
            } else if (n == "ieee754equals" && kx >= 7 && kx == ky) {
                val p = pair(a[0]!!, a[1]!!, kx, kx)
                r = d(w)
                emit(if (kx == 7) Op.FEQ else Op.DEQ, r, p.first, p.second)
            } else if (n == "ieee754equals") {
                val b = alloc(2)
                evTo(a[0]!!, b, 0)
                evTo(a[1]!!, b + 1, 0)
                native(rtn("ieeeEq"), b)
                return b to 1
            } else {
                val p = pair(a[0]!!, a[1]!!, 0, 0)
                r = d(w)
                emit(Op.EQO, r, p.first, p.second)
            }
            return r to 1
        }
        "less",
        "lessOrEqual",
        "greater",
        "greaterOrEqual" -> {
            val k =
                kindOf(a[0]!!.type).let {
                    if (it == 0) kindOf(e.symbol.owner.parameters[0].type) else it
                }
            val fk = if (k <= 6) 6 else k
            val p = compared(e, fk)
            val r = d(w)
            val gt = n[0] == 'g'
            val x = if (gt) p.second else p.first
            val y = if (gt) p.first else p.second
            val oe = n.endsWith("Equal")
            emit(
                when (fk) {
                    6 -> if (oe) Op.LE else Op.LT
                    7 -> if (oe) Op.FLE else Op.FLT
                    else -> if (oe) Op.DLE else Op.DLT
                },
                r,
                x,
                y,
            )
            return r to 1
        }
    }
    return null
}

internal fun FnGen.prim(pcn: String, n: String, e: IrCall, w: Int): Pair<Int, Int>? {
    val a = e.arguments
    val rk0 =
        when (pcn) {
            "kotlin.Boolean" -> 1
            "kotlin.Byte" -> 2
            "kotlin.Short" -> 3
            "kotlin.Char" -> 4
            "kotlin.Int" -> 5
            "kotlin.Long" -> 6
            "kotlin.Float" -> 7
            "kotlin.Double" -> 8
            else -> 0
        }
    if (rk0 == 0) {
        if (pcn == "kotlin.String") {
            if (n == "<get-length>") {
                val s = operand(a[0]!!, 0, null)
                val r = d(w)
                emit(Op.SLEN, r, s)
                return r to 5
            }
            if (n == "get") {
                val p = pair(a[0]!!, a[1]!!, 0, 5)
                val r = d(w)
                emit(Op.SCH, r, p.first, p.second)
                return r to 4
            }
            return null
        }
        if (pcn.endsWith("Array") && pcn.count { it == '.' } == 1 && !pcn.startsWith("kotlin.U")) {
            val k =
                if (pcn == "kotlin.Array") 0 else kindOf(primElem(pcn.substring(7)) ?: return null)
            when (n) {
                "<get-size>" -> {
                    val s = operand(a[0]!!, 0, null)
                    val r = d(w)
                    emit(Op.ALN, r, s)
                    return r to 5
                }
                "get" -> {
                    val p = pair(a[0]!!, a[1]!!, 0, 5)
                    val r = tmp()
                    when (k) {
                        0 -> emit(Op.AGO, r, p.first, p.second)
                        5 -> emit(Op.AGI, r, p.first, p.second)
                        else -> emit(Op.AGT, r, p.first, p.second, k)
                    }
                    return r to k
                }
                "set" -> {
                    (subst(a[0]!!.type) as? IrSimpleType)
                        ?.arguments
                        ?.singleOrNull()
                        ?.typeOrNull
                        ?.let {
                            noRealEnum("an array", it, a[2])
                        }
                    val x = tmp()
                    evTo(a[0]!!, x, 0)
                    val i = tmp()
                    evTo(a[1]!!, i, 5)
                    val v = tmp()
                    evTo(a[2]!!, v, k)
                    aset(k, x, i, v)
                    return x to 0
                }
            }
        }
        return null
    }
    if (a.isEmpty()) return null
    val fn = e.symbol.owner
    val ret = kindOf(fn.returnType)
    val x = a[0]!!
    fun bin(op: Int, k: Int, k2: Int = k): Pair<Int, Int> {
        val p = pair(x, a[1]!!, k, k2)
        val r = d(if (ret == k) w else -1)
        emit(op, r, p.first, p.second)
        if (ret in 2..4) {
            conv(r, 5, r, ret)
        }
        return r to ret
    }
    val ok = if (ret in 2..5) 5 else ret
    when (n) {
        "plus",
        "minus",
        "times",
        "div",
        "rem" -> {
            if (ret == 0) return null
            val i = listOf("plus", "minus", "times", "div", "rem").indexOf(n)
            if (ok == 5 && i < 2 && a[1] is IrConst && kindOf(a[1]!!.type) in 2..5) {
                val s = operand(x, 5, null)
                val r = d(if (ret == 5) w else -1)
                val c = ci(a[1] as IrConst)
                emit(Op.ADDI, r, s, if (i == 0) c else -c)
                if (ret != 5) conv(r, 5, r, ret)
                return r to ret
            }
            return bin(
                when (ok) {
                    5 -> Op.ADD
                    6 -> Op.LADD
                    7 -> Op.FADD
                    else -> Op.DADD
                } + i,
                ok,
            )
        }
        "and",
        "or",
        "xor" ->
            return bin(
                when (n) {
                    "and" -> Op.AND
                    "or" -> Op.OR
                    else -> Op.XOR
                },
                rk0,
            )
        "shl",
        "shr",
        "ushr" ->
            return bin(
                (if (rk0 == 6) Op.LSHL else Op.SHL) + listOf("shl", "shr", "ushr").indexOf(n),
                rk0,
                5,
            )
        "inv" -> {
            val s = operand(x, rk0, null)
            val r = d(w)
            emit(Op.INV, r, s)
            return r to rk0
        }
        "not" -> {
            val s = operand(x, 1, null)
            val r = d(w)
            emit(Op.NOT, r, s)
            return r to 1
        }
        "unaryPlus" -> {
            val s = operand(x, ret, null)
            return s to ret
        }
        "unaryMinus" -> {
            val s = operand(x, ok, null)
            val r = d(w)
            emit(
                when (ok) {
                    5 -> Op.NEG
                    6 -> Op.LNEG
                    7 -> Op.FNEG
                    else -> Op.DNEG
                },
                r,
                s,
            )
            return r to ret
        }
        "inc",
        "dec" -> {
            val s = operand(x, ok, null)
            val r = d(w)
            val c = if (n == "inc") 1 else -1
            when (ok) {
                5 -> emit(Op.ADDI, r, s, c)
                6 -> {
                    val t = tmp()
                    emit(Op.LDI, t, c)
                    emit(Op.LADD, r, s, t)
                }
                7 -> {
                    val t = tmp()
                    long(t, c.toFloat().toRawBits().toLong())
                    emit(Op.FADD, r, s, t)
                }
                else -> {
                    val t = tmp()
                    long(t, c.toDouble().toRawBits())
                    emit(Op.DADD, r, s, t)
                }
            }
            if (ret in 2..4) conv(r, 5, r, ret)
            return r to ret
        }
        "toByte",
        "toShort",
        "toChar",
        "toInt",
        "toLong",
        "toFloat",
        "toDouble" -> {
            val s = operand(x, rk0, null)
            if (rk0 == ret) return s to ret
            val r = d(w)
            conv(s, rk0, r, ret)
            return r to ret
        }
        "compareTo" -> {
            val k1 = kindOf(fn.parameters[1].type)
            if (k1 == 0) return null
            val k = maxOf(rk0, k1).let { if (it <= 6) 6 else it }
            val p = pair(x, a[1]!!, k, k)
            val r = d(w)
            emit(
                when (k) {
                    6 -> Op.CMPJ
                    7 -> Op.CMPF
                    else -> Op.CMPD
                },
                r,
                p.first,
                p.second,
            )
            return r to 5
        }
        "equals" -> {
            val p = pair(x, a[1]!!, 0, 0)
            val r = d(w)
            emit(Op.EQO, r, p.first, p.second)
            return r to 1
        }
    }
    return null
}
