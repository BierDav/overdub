@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler

import at.quickme.overdub.Op
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.types.isNullable
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

class FnGen(
    val g: Gen,
    val f: GFn,
    val node: Any,
    val parent: FnGen?,
    val cls: GCls?,
    val tsub: Map<IrTypeParameterSymbol, IrType> = emptyMap(),
    val inst: Any = Unit,
) {
    var vars = LinkedHashMap<Any, Any>()
    var top = 0
    var thisReg = -1
    var initClass: IrClass? = null
    var curT: Map<IrTypeParameterSymbol, IrType> = tsub
    var curInst: Any = inst
    private var tries = ArrayList<TryCtx>()
    private var targets = LinkedHashMap<IrSymbol, Target>()
    private val loops = LinkedHashMap<IrLoop, LoopT>()

    private class NT(val id: Int, val label: Label, val dst: Int, val k: Int, val depth: Int)

    private val nts = LinkedHashMap<Any, NT>()
    private var tokenReg = -1
    private var ctorOf: IrClass? = null
    private val caps = ArrayList<Any>()

    // ---- emission
    fun emit(op: Int, vararg a: Int) {
        f.add(op)
        for (x in a) f.add(x)
    }

    private fun fix(kind: Char, v: Any, op: Int) {
        f.fixes.add(Fix(f.n, kind, v, op))
        f.add(-1)
    }

    fun op(op: Int, kind: Char, v: Any, b: Int) {
        val p = f.n
        f.add(op)
        fix(kind, v, p)
        f.add(b)
    }

    fun emit2(op: Int, d: Int, kind: Char, v: Any) {
        val p = f.n
        f.add(op)
        f.add(d)
        fix(kind, v, p)
    }

    fun fix1(op: Int, kind: Char, v: Any, r: Int) {
        val p = f.n
        f.add(op)
        fix(kind, v, p)
        f.add(r)
    }

    fun str(d: Int, s: String) = emit2(Op.LDS, d, 'S', s)

    fun alloc(n: Int): Int {
        val r = top
        top += n
        if (top > f.nregs) f.nregs = top
        return r
    }

    fun tmp() = alloc(1)

    fun mark(l: Label) {
        l.pos = f.n
    }

    private val labels = ArrayList<Label>()

    fun jmp(l: Label, op: Int = Op.JMP, vararg a: Int) {
        f.add(op)
        for (x in a) f.add(x)
        l.uses.add(f.n)
        labels.add(l)
        f.add(-7)
    }

    fun conv(s: Int, sk: Int, d: Int, dk: Int) {
        when {
            sk == dk -> if (s != d) emit(if (sk == 0) Op.MOVO else Op.MOVP, d, s)
            sk == 0 -> emit(Op.UNB, d, s, dk)
            dk == 0 -> emit(Op.BOX, d, s, sk)
            sk == 1 || dk == 1 -> no("Boolean conversion")
            sk <= 5 && dk == 6 -> if (s != d) emit(Op.MOVP, d, s)
            else -> emit(Op.CONV, d, s, sk * 16 + dk)
        }
    }

    fun native(n: Native, b: Int) {
        if (n.key.endsWith(".\$stable") || n.key.endsWith("\$stableprop_getter():kotlin.Int"))
            if (!g.offers(n)) {
                emit(Op.LDI, b, 8)
                return
            } // unknown stability: "unstable" is always safe, Compose then compares by identity
        g.native(n)
        op(if (n.suspend) Op.CALNS else Op.CALN, 'N', n.key, b)
        if (n.suspend) needSuspend(n.key)
    }

    private fun needSuspend(w: String) {
        if (!f.suspend)
            no("suspend call inside an inline lambda that is not inlined by the patch compiler: $w")
    }

    fun finish() {
        for (l in labels) for (u in l.uses) f.code[u] = l.pos
        f.code = f.code.copyOf(f.n)
    }

    // ---- entry points
    fun bindParam(s: Any, k: Int): Int {
        val r = tmp()
        vars[s] = Loc(r, k, false)
        return r
    }

    fun start() {
        for ((s, l) in vars.entries.toList()) {
            l as Loc
            if (s in g.an.refs && !l.ref) {
                val r = tmp()
                emit(Op.NREF, r)
                emit(if (l.k == 0) Op.RSO else Op.RSP, r, l.reg)
                vars[s] = Loc(r, l.k, true)
            }
        }
        if (node in g.an.nlrNodes) {
            tokenReg = tmp()
            emit(Op.NREF, tokenReg)
            vars[Token(node)] = Loc(tokenReg, 0, false)
        }
    }

    fun withNlr(body: () -> Unit) {
        val s = f.n
        body()
        if (tokenReg < 0 || nts.isEmpty()) return
        val e = f.n
        val h = f.n
        top = maxOf(top, f.nregs)
        val ex = tmp()
        for ((_, t) in nts) {
            val l = Label()
            f.add(Op.JNLR)
            f.add(ex)
            f.add(tokenReg)
            f.add(t.id)
            l.uses.add(f.n)
            labels.add(l)
            f.add(-7)
            t.label.also {}
            pend.add(l to t)
        }
        emit(Op.THR, ex)
        f.handlers.add(intArrayOf(s, e, h, ex))
        for ((l, t) in pend) {
            mark(l)
            if (t.dst >= 0) {
                val r = tmp()
                emit(Op.RGO, r, tokenReg)
                if (t.dst == Int.MAX_VALUE) ret(r, 0) else conv(r, 0, t.dst, t.k)
            }
            if (t.dst != Int.MAX_VALUE) jmp(t.label)
        }
    }

    private val pend = ArrayList<Pair<Label, NT>>()

    private fun ret(r: Int, k: Int) {
        if (f.ret == 0) {
            if (k == 0) emit(Op.RTO, r)
            else {
                val t = tmp()
                conv(r, k, t, 0)
                emit(Op.RTO, t)
            }
        } else {
            val t = tmp()
            conv(r, k, t, f.ret)
            emit(Op.RTP, t)
        }
    }

    fun function(fn: IrFunction, order: List<IrValueParameter> = fn.parameters) {
        for (p in order) bindParam(p.symbol, kindOf(p.type))
        if (fn is IrConstructor) {
            val c = fn.parentAsClass
            if (!g.isInterp(c)) no("constructor of a native class")
            ctorOf = c
        } // ctor params: see ctorFn
        for (c in f.capsList) {
            bindParam(c, capKind(c))
            vars[c] = Loc((vars[c] as Loc).reg, capKind(c), c in g.an.refs)
        }
        fn.dispatchReceiverParameter?.let { thisReg = (vars[it.symbol] as Loc).reg }
        if (g.jvm && fn.hasAnnotation(SYNCHRONIZED)) {
            if (thisReg != 0 || f.suspend) no("@Synchronized function without an instance to lock")
            f.sync = true
        }
        start()
        (fn.parent as? IrFile)?.let { fi ->
            if (cls == null && g.startsFile(fi)) {
                val t = tmp()
                emit2(Op.GST, t, 'V', g.touchStatic(fi))
            }
        }
        if (fn is IrSimpleFunction && fn.isTailrec) {
            tailFn = fn
            tails =
                org.jetbrains.kotlin.backend.common
                    .collectTailRecursionCalls(fn, { false }, { false })
                    .ir
            mark(tailTop)
        }
        withNlr {
            body(
                fn.body
                    ?: no(
                        "no body: ${fn.name} ${fn.origin} in ${(fn.parent as? IrDeclarationWithName)?.name} ${(fn as? IrSimpleFunction)?.correspondingPropertySymbol?.owner?.isDelegated}"
                    )
            )
            if (fn.returnType.isUnit() || f.ret == 0) emit(Op.RTU) else emitErr(4, "missing return")
        }
        finish()
    }

    private fun capKind(c: Any) =
        when (c) {
            is Token -> 0
            is IrValueSymbol -> kindOf(c.owner.type)
            else -> 0
        }

    fun body(b: IrBody) {
        when (b) {
            is IrBlockBody -> for (s in b.statements) stmt(s)
            is IrExpressionBody -> {
                val k = kindOf(b.expression.type)
                val d = tmp()
                evTo(b.expression, d, f.ret)
                emit(if (f.ret == 0) Op.RTO else Op.RTP, d)
            }
            else -> no("synthetic body")
        }
    }

    private fun emitErr(k: Int, s: String?) {
        if (s == null) emit(Op.ERR, k, -1)
        else {
            val p = f.n
            f.add(Op.ERR)
            f.add(k)
            fix('S', s, p)
        }
    }

    // ---- variables
    private fun lookup(s: Any): Any {
        vars[s]?.let {
            return it
        }
        return lookupThis(s)
            ?: no(
                "unresolved captured value ${(s as? IrValueSymbol)?.owner?.name ?: s} in ${f.name}"
            )
    }

    private fun lookupThis(s: Any): Loc? {
        var c = cls ?: (null)
        if (thisReg < 0) return null
        if (c == null) { // native inner class: this@Outer
            val pc = initClass ?: (node as? IrFunction)?.parentClassOrNull ?: return null
            if (
                s is IrValueSymbol &&
                    pc.isInner &&
                    (pc.parent as? IrClass)?.thisReceiver?.symbol === s
            ) {
                val b = tmp()
                emit(Op.MOVO, b, thisReg)
                native(Native("outer:" + Keys.cls(pc), pc.outerFile(), "outer", pc), b)
                return Loc(b, 0, false)
            }
            return null
        }
        var r = thisReg
        while (true) {
            val i = c!!.fieldIdx[s]
            if (i != null && !viaOuter(c, s)) {
                val t = tmp()
                val k = if (s in g.an.refs) 0 else capKind(s)
                emit(if (k == 0) Op.GFO else Op.GFP, t, r, i)
                return Loc(t, capKind(s), s in g.an.refs)
            }
            if (s is IrValueSymbol && c.ir?.thisReceiver?.symbol === s) return Loc(r, 0, false)
            val ir = c.ir ?: return null
            val p = (ir.parent as? IrClass)
            if (p == null || !ir.isInner) return null
            val oi = c.fieldIdx[p.thisReceiver!!.symbol] ?: return null
            val t = tmp()
            emit(Op.GFO, t, r, oi)
            r = t
            if (!g.isInterp(p)) return if (p.thisReceiver!!.symbol === s) Loc(r, 0, false) else null
            c = g.cls(p, curT, curInst)
        }
    }

    /**
     * An inner class of a local class must see the captures of its outer instance, not those of the
     * place where it was created.
     */
    private fun viaOuter(c: GCls, s: Any): Boolean {
        val ir = c.ir ?: return false
        val p = ir.parent as? IrClass ?: return false
        return ir.isInner &&
            s !== p.thisReceiver?.symbol &&
            g.isInterp(p) &&
            g.cls(p, curT, curInst).fieldIdx[s] != null
    }

    private fun load(l: Loc, d: Int): Int =
        if (!l.ref) l.reg
        else {
            val t = if (d >= 0) d else tmp()
            emit(if (l.k == 0) Op.RGO else Op.RGP, t, l.reg)
            t
        }

    private fun setVar(s: IrValueSymbol, e: IrExpression) {
        val l = lookup(s) as? Loc ?: no("assign to lambda")
        if (l.ref) {
            val m = top
            val t = tmp()
            evTo(e, t, l.k)
            emit(if (l.k == 0) Op.RSO else Op.RSP, l.reg, t)
            top = m
        } else evTo(e, l.reg, l.k)
    }

    private fun declare(v: IrVariable) {
        val k = kindOf(v.type)
        if (v.symbol in g.an.refs) {
            val r = tmp()
            emit(Op.NREF, r)
            vars[v.symbol] = Loc(r, k, true)
            v.initializer?.let {
                val m = top
                val t = tmp()
                evTo(it, t, k)
                emit(if (k == 0) Op.RSO else Op.RSP, r, t)
                top = m
            }
        } else {
            val r = tmp()
            val i = v.initializer
            if (i != null) evTo(i, r, k) else if (k == 0) emit(Op.NUL, r)
            vars[v.symbol] = Loc(r, k, false)
        }
    }

    // ---- statements
    fun stmt(s: IrStatement) {
        when (s) {
            is IrVariable -> declare(s)
            // unlike those of a block, its variables belong to the scope around it
            is IrComposite -> s.statements.forEach(::stmt)
            is IrExpression -> {
                if (
                    s is IrTypeOperatorCall &&
                        s.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT &&
                        s.argument is IrComposite
                )
                    return stmt(s.argument)
                val m = top
                effect(s)
                top = m
            }
            is IrFunction,
            is IrClass,
            is IrTypeAlias -> {}
            is IrLocalDelegatedProperty -> {
                s.delegate?.let { declare(it) }
            }
            else -> no("statement ${s::class.simpleName}")
        }
    }

    private fun scoped(b: () -> Unit) {
        val m = top
        b()
        top = m
    }

    /** The expression whose value nobody reads. */
    private var ignored: IrExpression? = null

    fun effect(e: IrExpression) {
        when (e) {
            is IrConst,
            is IrGetValue -> {}
            is IrReturnableBlock -> {
                val l = Label()
                targets[e.symbol] = Target(-1, 0, l, tries.size, false)
                val m = top
                for (s in e.statements) stmt(s)
                top = m
                mark(l)
            }
            is IrContainerExpression -> {
                if (e.origin == IrStatementOrigin.FOR_LOOP && forLoop(e)) return
                val m = top
                for (s in e.statements) stmt(s)
                top = m
            }
            is IrWhen -> {
                val end = Label()
                for ((i, b) in e.branches.withIndex()) {
                    val next = Label()
                    val c = b.condition
                    if (!(c is IrConst && c.value == true)) scoped { cond(c, next, false) }
                    scoped { effect(b.result) }
                    if (i < e.branches.size - 1) jmp(end)
                    mark(next)
                }
                mark(end)
            }
            is IrWhileLoop -> {
                val c = Label()
                val b = Label()
                loops[e] = LoopT(b, c, tries.size)
                mark(c)
                scoped { cond(e.condition, b, false) }
                scoped { e.body?.let { effect(it) } }
                jmp(c)
                mark(b)
            }
            is IrDoWhileLoop -> {
                val s = Label()
                val c = Label()
                val b = Label()
                loops[e] = LoopT(b, c, tries.size)
                mark(s)
                val m = top
                val body = e.body
                if (body is IrContainerExpression) for (x in body.statements) stmt(x)
                else body?.let { effect(it) }
                mark(c)
                cond(e.condition, s, true)
                top = m
                mark(b)
            }
            is IrTypeOperatorCall ->
                if (e.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT) effect(e.argument)
                else ev(e)
            is IrSetValue -> setVar(e.symbol, e.value)
            is IrTry -> tryExpr(e, -1, 0)
            else -> {
                ignored = e
                ev(e)
            }
        }
    }

    // ---- expressions
    fun evTo(e: IrExpression, d: Int, k: Int) {
        val m = top
        when {
            e is IrReturnableBlock -> {
                val l = Label()
                targets[e.symbol] = Target(d, k, l, tries.size, false)
                seq(e.statements, d, k)
                mark(l)
            }
            // Compose passes omitted value-class arguments as "0 reinterpreted as
            // Color/Dp/TextUnit"; the callee ignores it, but it must be a real instance
            e is IrContainerExpression && k == 0 && e.isZero() -> {
                val b = tmp()
                native(Native("zero:" + Keys.ty(e.type), null, "zero", e.type, extra = e), b)
                emit(Op.MOVO, d, b)
            }
            e is IrContainerExpression -> {
                seq(e.statements, d, k)
                // their registers are free now, so a later use must not find them
                if (e is IrComposite)
                    for (x in e.statements) if (x is IrVariable) vars.remove(x.symbol)
            }
            e is IrWhen &&
                !(e.origin == IrStatementOrigin.ANDAND || e.origin == IrStatementOrigin.OROR) -> {
                val end = Label()
                var els = false
                for (b in e.branches) {
                    val next = Label()
                    val c = b.condition
                    if (c is IrConst && c.value == true) els = true
                    else scoped { cond(c, next, false) }
                    evTo(b.result, d, k)
                    jmp(end)
                    mark(next)
                    if (els) break
                }
                if (!els) {
                    if (k == 0) emit(Op.UNT, d)
                }
                mark(end)
            }
            e is IrTry -> tryExpr(e, d, k)
            e.type.isUnit() &&
                e !is IrGetValue &&
                e !is IrConst &&
                !(e is IrTypeOperatorCall &&
                    e.operator != IrTypeOperator.IMPLICIT_COERCION_TO_UNIT) -> {
                effect(e)
                if (k == 0) emit(Op.UNT, d)
            }
            else -> {
                val ek = kindOf(e.type)
                val r = ev(e, if (ek == k) d else -1)
                if (!e.type.isNothing()) conv(r, ek, d, k)
            }
        }
        top = m
    }

    private fun seq(ss: List<IrStatement>, d: Int, k: Int) {
        if (ss.isEmpty()) {
            if (k == 0) emit(Op.UNT, d)
            return
        }
        for (i in 0 until ss.size - 1) stmt(ss[i])
        val l = ss.last()
        if (l is IrExpression) evTo(l, d, k)
        else {
            stmt(l)
            if (k == 0) emit(Op.UNT, d)
        }
    }

    private fun d(want: Int) = if (want >= 0) want else tmp()

    /** Evaluates into some register, in the kind of e.type. */
    fun ev(e: IrExpression, w: Int = -1): Int =
        when (e) {
            is IrConst -> {
                val u = (e.type as? IrSimpleType)?.classOrNull?.owner?.name?.asString()
                if (
                    e.value != null &&
                        u in setOf("UInt", "ULong", "UByte", "UShort") &&
                        kindOf(e.type) == 0
                ) {
                    val b = tmp()
                    val v = (e.value as Number).toLong()
                    if (u == "UInt") emit(Op.LDI, b, v.toInt()) else long(b, v)
                    native(rtn("mk$u"), b)
                    b
                } else const(e, d(w))
            }
            is IrGetValue -> {
                val l = lookup(e.symbol)
                if (l is LamArg) lambda(l.e, d(w))
                else {
                    l as Loc
                    val r = load(l, if (kindOf(e.type) == l.k) w else -1)
                    if ((e.symbol.owner as? IrVariable)?.isLateinit == true) {
                        val ok = Label()
                        jmp(ok, Op.JNN, r)
                        emitErr(
                            1,
                            "lateinit property ${e.symbol.owner.name} has not been initialized",
                        )
                        mark(ok)
                    }
                    val k = kindOf(e.type)
                    if (k != l.k) {
                        val t = d(w)
                        conv(r, l.k, t, k)
                        t
                    } else r
                }
            }
            is IrSetValue -> {
                setVar(e.symbol, e.value)
                d(w).also { emit(Op.UNT, it) }
            }
            is IrCall -> call(e, w)
            is IrConstructorCall -> ctorCall(e, w)
            is IrTypeOperatorCall -> typeOp(e, w)
            is IrStringConcatenation -> {
                val parts = e.arguments
                val b = alloc(parts.size)
                for ((i, a) in parts.withIndex()) evTo(a, b + i, 0)
                val r = d(w)
                emit(Op.CAT, r, b, parts.size)
                r
            }
            is IrFunctionExpression -> lambda(e, d(w))
            is IrGetObjectValue -> obj(e.symbol.owner, w)
            is IrGetEnumValue -> {
                val c = e.symbol.owner.parentAsClass
                if (g.isInterp(c)) {
                    val a = tmp()
                    val i = tmp()
                    emit2(Op.GST, a, 'V', g.enumStatic(c))
                    emit(
                        Op.LDI,
                        i,
                        c.declarations.filterIsInstance<IrEnumEntry>().indexOf(e.symbol.owner),
                    )
                    val r = d(w)
                    emit(Op.AGO, r, a, i)
                    r
                } else {
                    val b = tmp()
                    native(
                        Native(
                            "entry:" + Keys.cls(c) + "." + e.symbol.owner.name,
                            c.fileIfApp(),
                            "entry",
                            e.symbol.owner,
                        ),
                        b,
                    )
                    b
                }
            }
            is IrVararg -> vararg(e, w)
            is IrThrow -> {
                val r = ev(e.value)
                emit(Op.THR, r)
                r
            }
            is IrReturn -> {
                doReturn(e)
                0
            }
            is IrBreak -> {
                jumpLoop(e.loop, true)
                0
            }
            is IrContinue -> {
                jumpLoop(e.loop, false)
                0
            }
            is IrGetField -> getField(e, w)
            is IrSetField -> {
                setField(e)
                d(w).also { emit(Op.UNT, it) }
            }
            is IrFunctionReference -> fnRef(e, w)
            is IrPropertyReference -> propRef(e, w)
            is IrLocalDelegatedPropertyReference -> {
                val b = alloc(2)
                emit(Op.NUL, b)
                emit(Op.NUL, b + 1)
                val r = d(w)
                f.add(Op.PREF)
                f.add(r)
                fix('S', e.symbol.owner.name.asString(), f.n - 2)
                f.add(b)
                f.add(0)
                r
            }
            is IrGetClass -> {
                val a = tmp()
                evTo(e.argument, a, 0)
                val r = d(w)
                emit(Op.KCLS, r, a)
                r
            }
            is IrClassReference -> {
                val t = subst(e.classType)
                val c =
                    (t.classifierOrNull as? IrClassSymbol)?.owner ?: no("::class of type parameter")
                if (g.isInterp(c)) {
                    val r = d(w)
                    emit2(Op.KCC, r, 'C', g.cls(c, emptyMap()))
                    return r
                }
                val b = tmp()
                native(Native("kcls:" + Keys.ty(t), c.fileIfApp(), "kcls", t), b)
                b
            }
            is IrWhen,
            is IrContainerExpression,
            is IrTry -> {
                if (
                    e is IrWhen &&
                        (e.origin == IrStatementOrigin.ANDAND || e.origin == IrStatementOrigin.OROR)
                )
                    boolVal(e, w)
                else {
                    val r = d(w)
                    evTo2(e, r)
                    r
                }
            }
            is IrLoop -> {
                effect(e)
                d(w).also { emit(Op.UNT, it) }
            }
            is IrRichFunctionReference -> richFn(e, w)
            is IrRichPropertyReference -> richProp(e, w)
            else -> no("expression ${e::class.simpleName}")
        }

    private fun evTo2(e: IrExpression, r: Int) {
        val t = tmp()
        evTo(e, t, kindOf(e.type))
        conv(t, kindOf(e.type), r, kindOf(e.type))
    }

    private fun boolVal(e: IrExpression, w: Int): Int {
        val r = tmp()
        val no = Label()
        val end = Label()
        scoped { cond(e, no, false) }
        emit(Op.LDI, r, 1)
        jmp(end)
        mark(no)
        emit(Op.LDI, r, 0)
        mark(end)
        return r
    }

    private fun IrClass.fileIfApp() = if (g.isApp(this)) outerFile() else null

    fun const(e: IrConst, r: Int): Int {
        val v = e.value
        val k = kindOf(e.type)
        when {
            v == null -> emit(Op.NUL, r)
            v is String -> str(r, v)
            else -> {
                val sk =
                    when (v) {
                        is Boolean -> 1
                        is Byte -> 2
                        is Short -> 3
                        is Char -> 4
                        is Int -> 5
                        is Long -> 6
                        is Float -> 7
                        is Double -> 8
                        else -> no("const $v")
                    }
                val rr = if (k == 0) tmp() else r
                when (v) {
                    is Boolean -> emit(Op.LDI, rr, if (v) 1 else 0)
                    is Char -> emit(Op.LDI, rr, v.code)
                    is Float -> long(rr, v.toRawBits().toLong())
                    is Double -> long(rr, v.toRawBits())
                    is Long ->
                        if (v in Int.MIN_VALUE..Int.MAX_VALUE) emit(Op.LDI, rr, v.toInt())
                        else long(rr, v)
                    else -> {
                        emit(Op.LDI, rr, (v as Number).toInt())
                        g.groupKeys[e]?.let { f.groupKeys[f.n - 1] = it }
                        g.callFlags[e]?.let { f.callFlags[f.n - 1] = it }
                    }
                }
                if (k == 0) emit(Op.BOX, r, rr, sk) else if (k != sk) conv(rr, sk, rr, k)
            }
        }
        return r
    }

    private fun long(r: Int, v: Long) = emit2(Op.LDJ, r, 'L', v)

    /** Puts the `object` [c] into the register of `this` if [e] uses it. */
    fun loadThis(c: IrClass, e: IrElement) {
        val self = c.thisReceiver!!.symbol
        var used = false
        e.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (!used) element.acceptChildrenVoid(this)
                }

                override fun visitGetValue(expression: IrGetValue) {
                    if (expression.symbol === self) used = true
                }
            }
        )
        if (used) emit(Op.MOVO, thisReg, obj(c, -1))
    }

    private fun obj(c: IrClass, w: Int): Int {
        if (c.kotlinFqName.asString() == "kotlin.Unit") return d(w).also { emit(Op.UNT, it) }
        if (g.isInterp(c)) return d(w).also { emit2(Op.GST, it, 'V', g.objStatic(c)) }
        val b = tmp()
        native(Native("obj:" + Keys.cls(c), c.fileIfApp(), "obj", c), b)
        return b
    }

    // ---- conditions
    fun cond(e: IrExpression, t: Label, sense: Boolean) {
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

    private fun ci(c: IrConst): Int =
        when (val v = c.value) {
            is Boolean -> if (v) 1 else 0
            is Char -> v.code
            else -> (v as Number).toInt()
        }

    private fun IrFunction.isBuiltin() =
        (parent as? IrPackageFragment)?.packageFqName?.asString() == "kotlin.internal.ir"

    /** Evaluates two operands, protects the first against assignments in the second. */
    private fun pair(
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
    private fun compared(e: IrCall, k: Int) =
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
     * [box]: what is in the box if [e] is one, for example a smart cast from `Int?` that is
     * compared as Long.
     */
    private fun operand(e: IrExpression, k: Int, after: IrExpression?, box: Int = k): Int {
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

    // ---- jumps, try
    private fun unwind(
        depth: Int
    ) { // run finally blocks of the try contexts above depth, inner first
        val saved = ArrayList(tries)
        for (i in saved.size - 1 downTo depth) {
            val c = saved[i]
            closeSeg(c)
            while (tries.size > i) tries.removeAt(tries.size - 1)
            c.finally?.invoke()
        }
        tries = saved
        for (i in depth until tries.size) openSeg(tries[i])
    }

    private fun closeSeg(c: TryCtx) {
        if (c.open >= 0) {
            if (f.n > c.open) c.segs.add(intArrayOf(c.open, f.n))
            c.open = -1
        }
        if (c.fopen >= 0) {
            if (f.n > c.fopen) c.fsegs.add(intArrayOf(c.fopen, f.n))
            c.fopen = -1
        }
    }

    private fun openSeg(c: TryCtx) {
        if (c.wantOpen) c.open = f.n
        c.fopen = f.n
    }

    private fun doReturn(e: IrReturn) {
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
            if (!e.value.type.isNothing())
                unwindJump(0) { emit(if (f.ret == 0) Op.RTO else Op.RTP, r) }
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

    private fun unwindJump(depth: Int, j: () -> Unit) {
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

    private fun owner(s: IrSymbol): Pair<FnGen, Target?>? {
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

    private fun nt(s: Any, t: Target?): Int =
        nts.getOrPut(s) {
                if (t == null) NT(nts.size, Label(), Int.MAX_VALUE, 0, 0)
                else NT(nts.size, t.label, t.dst, t.k, t.depth)
            }
            .id

    private fun jumpLoop(l: IrLoop, brk: Boolean) {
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

    private fun tryExpr(e: IrTry, d: Int, k: Int) {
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

    // ---- types
    fun subst(t: IrType): IrType {
        if (curT.isEmpty() || t !is IrSimpleType) return t
        val c = t.classifier
        if (c is IrTypeParameterSymbol) {
            val s = curT[c] ?: return t
            return if (t.isMarkedNullable()) s.makeNullable() else s
        }
        return if (t.arguments.isEmpty()) t else t.substitute(curT)
    }

    /**
     * Type of `is`/`as`: a type parameter that is not reified is erased to its bound, also after
     * inlining.
     */
    private fun opType(t: IrType): IrType =
        if (((t as? IrSimpleType)?.classifier as? IrTypeParameterSymbol)?.owner?.isReified == false)
            t
        else subst(t)

    fun isType(r: Int, t0: IrType, d: Int) {
        val t = opType(t0) as? IrSimpleType ?: no("dynamic")
        val nul = t.isMarkedNullable()
        val end = Label()
        val c = t.classifier
        if (c is IrTypeParameterSymbol) {
            val b = c.owner.superTypes.firstOrNull()
            if (b == null || (b.isNullableAny())) {
                emit(Op.LDI, d, 1)
                return
            }
            return isType(r, if (t.isMarkedNullable()) b.makeNullable() else b, d)
        }
        if (nul) {
            emit(Op.LDI, d, 1)
            jmp(end, Op.JNUL, r)
        }
        val o = (c as IrClassSymbol).owner
        if (g.isInterp(o)) emit(Op.ISC, d, r).also { fix('C', g.cls(o, emptyMap()), f.n - 3) }
        else if (o.isAny()) {
            val y = Label()
            emit(Op.LDI, d, 1)
            jmp(y, Op.JNN, r)
            emit(Op.LDI, d, 0)
            mark(y)
        } else {
            val b = tmp()
            emit(Op.MOVO, b, r)
            native(Native("is:" + Keys.cls(o), if (g.isApp(o)) o.outerFile() else null, "is", o), b)
            emit(Op.MOVP, d, b)
        }
        mark(end)
    }

    private fun typeOp(e: IrTypeOperatorCall, w: Int): Int {
        val a = e.argument
        val ek = kindOf(e.type)
        when (e.operator) {
            IrTypeOperator.IMPLICIT_CAST,
            IrTypeOperator.IMPLICIT_DYNAMIC_CAST,
            IrTypeOperator.REINTERPRET_CAST,
            IrTypeOperator.IMPLICIT_INTEGER_COERCION -> {
                val ak = kindOf(a.type)
                if (ak == ek) return ev(a, w)
                val t = tmp()
                evTo(a, t, ak)
                val r = d(w)
                if (e.operator == IrTypeOperator.REINTERPRET_CAST && ak == 1 && ek == 5) {
                    emit(Op.MOVP, r, t)
                    return r
                } // since 2.5.20 Compose reads a Boolean as an Int on the JVM; registers already
                // hold 0 or 1
                conv(t, ak, r, ek)
                return r
            }
            IrTypeOperator.IMPLICIT_NOTNULL -> {
                val t = tmp()
                evTo(a, t, 0)
                emit(Op.NPE, t)
                val r = d(w)
                conv(t, 0, r, ek)
                return r
            }
            IrTypeOperator.IMPLICIT_COERCION_TO_UNIT -> {
                effect(a)
                return d(w).also { emit(Op.UNT, it) }
            }
            IrTypeOperator.INSTANCEOF,
            IrTypeOperator.NOT_INSTANCEOF -> {
                val t = tmp()
                evTo(a, t, 0)
                val r = tmp()
                isType(t, e.typeOperand, r)
                if (e.operator == IrTypeOperator.NOT_INSTANCEOF) emit(Op.NOT, r, r)
                return r
            }
            IrTypeOperator.CAST -> {
                val to = opType(e.typeOperand)
                val t = tmp()
                evTo(a, t, 0)
                if (
                    (e.typeOperand as? IrSimpleType)?.nullability ==
                        SimpleTypeNullability.DEFINITELY_NOT_NULL
                )
                    emit(Op.NPE, t)
                if (
                    to.isNullableAny() ||
                        (to.classifierOrNull is IrTypeParameterSymbol &&
                            (to.classifierOrNull as IrTypeParameterSymbol).owner.superTypes.all {
                                it.isNullableAny()
                            })
                ) {
                    val r = d(w)
                    conv(t, 0, r, ek)
                    return r
                }
                val b = tmp()
                isType(t, to, b)
                val ok = Label()
                jmp(ok, Op.JNZ, b)
                val p = f.n
                f.add(Op.CCE)
                f.add(t)
                fix('S', (to.classOrNull?.owner?.kotlinFqName?.asString() ?: "T"), p)
                mark(ok)
                val r = d(w)
                conv(t, 0, r, ek)
                return r
            }
            IrTypeOperator.SAFE_CAST -> {
                val t = tmp()
                evTo(a, t, 0)
                val b = tmp()
                isType(t, e.typeOperand, b)
                val ok = Label()
                jmp(ok, Op.JNZ, b)
                emit(Op.NUL, t)
                mark(ok)
                val r = d(w)
                conv(t, 0, r, ek)
                return r
            }
            IrTypeOperator.SAM_CONVERSION -> {
                val c = e.typeOperand.classOrNull!!.owner
                val b = tmp()
                evTo(a, b, 0)
                val end = Label()
                if (a.type.isNullable()) jmp(end, Op.JNUL, b)
                if (g.isInterp(c)) {
                    emit(Op.MOVO, b, samObj(c, b))
                    mark(end)
                    return b
                }
                checkSam(c)
                native(
                    Native(
                        "sam:" + Keys.cls(c),
                        if (g.isApp(c)) c.outerFile() else null,
                        "sam",
                        e.typeOperand,
                        extra = a.type,
                    ),
                    b,
                )
                mark(end)
                return b
            }
            else -> no("type operator ${e.operator}")
        }
    }

    /**
     * Kotlin/JVM wraps a function value wrongly if it is `suspend` and returns a value class around
     * an object, such as a [Result]: the caller gets a result inside of a result (KT-84305 fixed
     * this only for lambdas).
     */
    private fun checkSam(c: IrClass) {
        val wrong =
            g.jvm &&
                c.functions.any { m ->
                    val r = m.returnType.classOrNull?.owner?.valueClassRepresentation
                    m.isSuspend &&
                        r is InlineClassRepresentation<*> &&
                        kindOf(r.underlyingType as IrType) == 0
                }
        if (wrong) no("lambda as ${c.name}, a suspend function that returns a value class")
    }

    /** Lambda as an object of a `fun interface` that exists only in the patch. */
    private fun samObj(c: IrClass, clo: Int): Int {
        val o = tmp()
        emit2(Op.NEW, o, 'C', g.samCls(c))
        emit(Op.SFO, o, 0, clo)
        return o
    }

    /**
     * kotlinx.serialization finds a serializer through a reified type, which an interpreted class
     * does not have: put it together from the generated `serializer()` functions.
     */
    private fun serializer(t0: IrType): Int {
        val t = subst(t0) as? IrSimpleType ?: no("serializer of a dynamic type")
        val builtins = "kotlinx.serialization.builtins"
        fun call(f: IrSimpleFunction, a: List<Int>): Int =
            invoke(f, List(f.typeParameters.size) { null }, null, null) { i, dst, k ->
                    if (i < a.size) {
                        conv(a[i], 0, dst, k)
                        true
                    } else false
                }
                .first
        fun arg(i: Int) =
            serializer(
                (t.arguments[i] as? IrTypeProjection)?.type ?: no("serializer of a star projection")
            )
        val c = t.classOrNull?.owner ?: no("serializer of a type parameter")
        val n = c.kotlinFqName.asString()
        val s =
            when {
                n == "kotlin.collections.List" || n == "kotlin.collections.Collection" ->
                    call(g.refs(builtins, "ListSerializer").single(), listOf(arg(0)))
                n == "kotlin.collections.Set" ->
                    call(g.refs(builtins, "SetSerializer").single(), listOf(arg(0)))
                n == "kotlin.collections.Map" ->
                    call(g.refs(builtins, "MapSerializer").single(), listOf(arg(0), arg(1)))
                g.isApp(c) -> {
                    val co =
                        if (c.kind == ClassKind.OBJECT) c
                        else c.companionObject() ?: no("no serializer for ${c.name}")
                    val f =
                        co.functions.firstOrNull {
                            it.name.asString() == "serializer" &&
                                it.parameters.size == c.typeParameters.size + 1
                        } ?: no("no serializer for ${c.name}")
                    call(f, listOf(obj(co, -1)) + c.typeParameters.indices.map { arg(it) })
                }
                else -> {
                    val f =
                        g.refs(builtins, "serializer").firstOrNull {
                            it.parameters.size == 1 &&
                                (it.parameters[0].type.classOrNull?.owner?.parent as? IrClass) === c
                        } ?: no("serializer for $n")
                    call(f, listOf(obj(f.parameters[0].type.classOrNull!!.owner, -1)))
                }
            }
        if (!t.isMarkedNullable()) return s
        return call(g.refs(builtins, "<get-nullable>").single(), listOf(s))
    }

    private fun appType(t: IrType?): Boolean =
        t is IrSimpleType &&
            (t.classOrNull?.owner?.let { g.isApp(it) } == true ||
                t.arguments.any { appType((it as? IrTypeProjection)?.type) })

    /** The number of an array type of unsigned values, or -1. */
    private fun unsignedArray(t: IrType): Int =
        UNSIGNED_ARRAYS.indexOf(t.classOrNull?.owner?.kotlinFqName?.asString())

    private fun unsigned(kind: Int, elements: List<IrVarargElement>): Int {
        val b = alloc(3)
        native(rtn("spreadNew"), b)
        val l = tmp()
        emit(Op.MOVO, l, b)
        for (el in elements) {
            emit(Op.MOVO, b, l)
            if (el is IrSpreadElement) {
                evTo(el.expression, b + 1, 0)
                native(rtn("spreadAll"), b)
            } else {
                evTo(el as IrExpression, b + 1, 0)
                native(rtn("spreadAdd"), b)
            }
        }
        emit(Op.MOVO, b, l)
        emit(Op.LDI, b + 1, kind)
        native(rtn("unsignedArr"), b)
        return b
    }

    private fun vararg(e: IrVararg, w: Int): Int {
        val un = unsignedArray(e.type)
        if (un >= 0) return unsigned(un, e.elements)
        val et = subst(e.varargElementType)
        val ak = kindOf(e.varargElementType).let { if (e.type.isPrimArray()) it else 0 }
        val els = e.elements
        val arr = tmp()
        val i = tmp()
        if (els.none { it is IrSpreadElement }) {
            emit(Op.LDI, i, els.size)
            newArr(arr, i, ak, et)
            for ((x, el) in els.withIndex()) {
                val m = top
                val t = tmp()
                evTo(el as IrExpression, t, ak)
                val ix = tmp()
                emit(Op.LDI, ix, x)
                aset(ak, arr, ix, t)
                top = m
            }
            return arr
        }
        val b = alloc(3)
        native(rtn("spreadNew"), b)
        val l = tmp()
        emit(Op.MOVO, l, b)
        for (el in els) {
            emit(Op.MOVO, b, l)
            if (el is IrSpreadElement) {
                evTo(el.expression, b + 1, 0)
                native(rtn("spreadAll"), b)
            } else {
                evTo(el as IrExpression, b + 1, 0)
                native(rtn("spreadAdd"), b)
            }
        }
        emit(Op.MOVO, b, l)
        native(rtn("spreadSize"), b)
        emit(Op.MOVP, i, b)
        newArr(arr, i, ak, et)
        emit(Op.MOVO, b, l)
        emit(Op.MOVO, b + 1, arr)
        native(rtn("spreadFill"), b)
        return arr
    }

    private fun IrType.isPrimArray() =
        classOrNull?.owner?.let {
            val n = it.name.asString()
            n.endsWith("Array") &&
                n != "Array" &&
                (it.parent as? IrPackageFragment)?.packageFqName?.asString() == "kotlin"
        } == true

    private fun newArr(d: Int, n: Int, k: Int, et: IrType) {
        if (
            k == 0 &&
                g.jvm &&
                !(et.classifierOrNull is IrTypeParameterSymbol) &&
                !(et.classOrNull?.owner?.let { g.isInterp(it) || it.isAny() } ?: true)
        ) {
            val b = tmp()
            emit(Op.MOVP, b, n)
            // an array of arrays may also be a more general one if the installed app has only that
            val exact = "arr:" + Keys.element(et.makeNotNull())
            native(
                Native(
                    if (g.have?.invoke(exact) != false) exact
                    else "arr:" + Keys.ty(et.makeNotNull()),
                    et.classOrNull!!.owner.fileIfApp(),
                    "arr",
                    et,
                ),
                b,
            )
            emit(Op.MOVO, d, b)
        } else emit(Op.NAR, d, n, k)
    }

    private fun aset(k: Int, a: Int, i: Int, v: Int) {
        when (k) {
            0 -> emit(Op.ASO, a, i, v)
            5 -> emit(Op.ASI, a, i, v)
            else -> emit(Op.AST, a, i, v, k)
        }
    }

    fun rtn(n: String): Native {
        val s = g.rt(n)
        return Native("call:" + Keys.fn(s), null, "call", s)
    }

    // ---- fields
    private fun fieldOwner(fl: IrField): IrClass? = fl.parent as? IrClass

    private fun getField(e: IrGetField, w: Int): Int {
        val fl = e.symbol.owner
        val c = fieldOwner(fl)
        val k = kindOf(fl.type)
        val p = fl.correspondingPropertySymbol?.owner
        val r: Int
        if (p != null && p in g.newProps) {
            e.receiver?.let { effect(it) }
            val t = tmp()
            emit2(Op.GST, t, 'V', g.propStatic(p))
            r = tmp()
            conv(t, 0, r, k)
        } else if (g.added(fl) != null) {
            val x = g.added(fl)!!
            val o = addedOf(ev(e.receiver!!), x, fl)
            r = tmp()
            emit(if (k == 0) Op.GFO else Op.GFP, r, o, g.addedCls(x).fieldIdx[fl]!!)
        } else if (c != null && g.isInterp(c) && fl.name.asString() == "\$stable") {
            r = d(w)
            emit(Op.LDI, r, ((fl.initializer?.expression as? IrConst)?.value as? Int) ?: 8)
        } else if (c != null && g.isInterp(c)) {
            val o = ev(e.receiver ?: no("static field in patch class"))
            r = d(if (k == kindOf(e.type)) w else -1)
            emit(
                if (k == 0) Op.GFO else Op.GFP,
                r,
                o,
                g.cls(c, curT, curInst).let { it.fieldIdx[fl.symbol] ?: no("field ${fl.name}") },
            )
        } else {
            val b = tmp()
            e.receiver?.let { if (fl.isStatic) effect(it) else evTo(it, b, 0) }
            native(
                protectedMember(fl, e.receiver?.type)
                    ?: Native(
                        "gf:" + Keys.fld(fl),
                        if (g.isApp(fl)) fl.outerFile() else null,
                        "gf",
                        fl,
                    ),
                b,
            )
            r = b
        }
        if (p?.isLateinit == true) {
            val ok = Label()
            jmp(ok, Op.JNN, r)
            emitErr(1, "lateinit property ${p.name} has not been initialized")
            mark(ok)
        }
        if (k != kindOf(e.type)) {
            val t = tmp()
            conv(r, k, t, kindOf(e.type))
            return t
        }
        return r
    }

    /** The object with the added fields of [o]. */
    private fun addedOf(o: Int, x: Extended, fl: IrField): Int {
        val b = tmp()
        emit(Op.MOVO, b, o)
        native(Native("gx:" + Keys.cls(x.c), x.c.outerFile(), "gx", x.c), b)
        val ok = Label()
        jmp(ok, Op.JNN, b)
        emitErr(
            4,
            "this ${x.c.name} was created by native code with a constructor that the patch does not know, so it has no ${fl.name}",
        )
        mark(ok)
        return b
    }

    private fun isSet(o: Int, x: Extended, fl: IrField): Int {
        val t = tmp()
        emit(Op.GFO, t, addedOf(o, x, fl), g.addedCls(x).fieldIdx[fl]!!)
        val z = tmp()
        emit(Op.NUL, z)
        val r = tmp()
        emit(Op.EQR, r, t, z)
        emit(Op.NOT, r, r)
        return r
    }

    private fun setAdded(o: Int, x: Extended, fl: IrField, v: Int) =
        emit(
            if (kindOf(fl.type) == 0) Op.SFO else Op.SFP,
            addedOf(o, x, fl),
            g.addedCls(x).fieldIdx[fl]!!,
            v,
        )

    private fun setField(e: IrSetField) {
        val fl = e.symbol.owner
        val c = fieldOwner(fl)
        val k = kindOf(fl.type)
        val p = fl.correspondingPropertySymbol?.owner
        if (p != null && p in g.newProps) {
            e.receiver?.let { effect(it) }
            val t = tmp()
            evTo(e.value, t, 0)
            fix1(Op.SST, 'V', g.propStatic(p), t)
        } else if (g.added(fl) != null) {
            val o = tmp()
            evTo(e.receiver!!, o, 0)
            val v = tmp()
            evTo(e.value, v, k)
            setAdded(o, g.added(fl)!!, fl, v)
        } else if (c != null && g.isInterp(c)) {
            val o = tmp()
            evTo(e.receiver!!, o, 0)
            val v = tmp()
            evTo(e.value, v, k)
            emit(
                if (k == 0) Op.SFO else Op.SFP,
                o,
                g.cls(c, curT, curInst).fieldIdx[fl.symbol]!!,
                v,
            )
        } else {
            val b = alloc(2)
            if (e.receiver != null && !fl.isStatic) {
                evTo(e.receiver!!, b, 0)
                evTo(e.value, b + 1, k)
            } else evTo(e.value, b, k)
            native(
                protectedMember(fl, e.receiver?.type, set = true)
                    ?: Native(
                        "sf:" + Keys.fld(fl),
                        if (g.isApp(fl)) fl.outerFile() else null,
                        "sf",
                        fl,
                    ),
                b,
            )
        }
    }

    // ---- lambdas and references
    /**
     * Kotlin 2.5 form of ::f, SAM lambdas and adapted references: a wrapper function plus bound
     * values. Closure layout: free parameters, bound values, captures.
     */
    private fun richClosure(fn: IrSimpleFunction, br: List<Pair<Int, Int>>, d: Int, key: String?) {
        val nb = br.size
        val order = fn.parameters.drop(nb) + fn.parameters.take(nb)
        val caps = g.an.free[fn].orEmpty().toList()
        val m = top
        val r =
            GFn(
                fn.name.asString() + "@" + f.name,
                order.map { kindOf(it.type) } +
                    caps.map { if (it in g.an.refs) 0 else capKind(it) },
                if (fn.isSuspend) 0 else kindOf(fn.returnType),
                fn.isSuspend,
            )
        r.capsList = caps
        FnGen(g, r, fn, this, cls, curT, curInst).function(fn, order)
        closure(d, r, br + capRegs(caps), order.size - nb, fn.isSuspend, key)
        top = maxOf(m, d + 1)
    }

    private fun bounds(l: List<IrExpression>, fn: IrSimpleFunction) = l.mapIndexed { i, e ->
        val t = tmp()
        val k = kindOf(fn.parameters[i].type)
        evTo(e, t, k)
        t to k
    }

    private fun richFn(e: IrRichFunctionReference, w: Int): Int {
        val fn = e.invokeFunction
        val d = d(w)
        val br = bounds(e.boundValues, fn)
        val sam =
            e.type.classOrNull?.owner?.takeIf {
                !isFn(it) && !it.isAny() && it.kotlinFqName.asString() != "kotlin.Function"
            }
        richClosure(
            fn,
            br,
            d,
            e.reflectionTargetSymbol?.let {
                Keys.fn(it.owner as IrFunction) +
                    "~" +
                    fn.parameters.size +
                    (if (e.hasUnitConversion) "u" else "") +
                    (if (e.hasSuspendConversion) "s" else "") +
                    (if (e.hasVarargConversion) "v" else "")
            },
        )
        if (sam == null) return d
        if (g.isInterp(sam)) return samObj(sam, d)
        checkSam(sam)
        val n = fn.parameters.size - br.size
        val b = tmp()
        emit(Op.MOVO, b, d)
        val bi = g.builtIns
        native(
            Native(
                "sam:" + Keys.cls(sam) + (if (fn.isSuspend) "!s" else ""),
                if (g.isApp(sam)) sam.outerFile() else null,
                "sam",
                e.type,
                extra =
                    (if (fn.isSuspend) bi.suspendFunctionN(n) else bi.functionN(n))
                        .symbol
                        .typeWith(List(n + 1) { bi.anyNType }),
            ),
            b,
        )
        return b
    }

    private fun richProp(e: IrRichPropertyReference, w: Int): Int {
        val gf = e.getterFunction
        val br = bounds(e.boundValues, gf)
        val b = alloc(2)
        val pk = (e.reflectionTargetSymbol?.owner as? IrProperty)?.let { "prop " + Keys.prop(it) }
        if (gf.body != null) richClosure(gf, br, b, pk) else emit(Op.NUL, b)
        val st = e.setterFunction
        if (st != null && st.body != null) richClosure(st, br, b + 1, null) else emit(Op.NUL, b + 1)
        val nm =
            when (val o = e.reflectionTargetSymbol?.owner) {
                is IrProperty -> o.name
                is IrLocalDelegatedProperty -> o.name
                else -> gf.name
            }.asString()
        val r = d(w)
        f.add(Op.PREF)
        f.add(r)
        fix('S', nm, f.n - 2)
        f.add(b)
        f.add(
            if (e.reflectionTargetSymbol?.owner is IrLocalDelegatedProperty) 0
            else gf.parameters.size - br.size
        )
        return r
    }

    private fun closure(
        d: Int,
        fn: GFn,
        capRegs: List<Pair<Int, Int>>,
        arity: Int,
        susp: Boolean,
        key: String?,
    ) {
        if (arity > 22) no("lambda with more than 22 parameters")
        val b = alloc(capRegs.size)
        for ((i, c) in capRegs.withIndex()) conv(c.first, c.second, b + i, c.second)
        val p = f.n
        f.add(Op.CLO)
        f.add(d)
        fix('I', fn, p)
        f.add(b)
        f.add(capRegs.size)
        f.add(arity)
        f.add(if (susp) 1 else 0)
        if (key == null) f.add(-1) else fix('S', key, p)
    }

    private fun capRegs(cs: Collection<Any>): List<Pair<Int, Int>> = cs.map { s ->
        val l = lookup(s)
        if (l !is Loc) no("inline lambda parameter captured by a real lambda")
        l.reg to (if (l.ref) 0 else l.k)
    }

    private fun child(fn: IrFunction): GFn {
        val caps = g.an.free[fn].orEmpty().toList()
        val r =
            GFn(
                fn.name.asString() + "@" + f.name,
                fn.parameters.map { kindOf(it.type) } +
                    caps.map { if (it in g.an.refs) 0 else capKind(it) },
                if (fn.isSusp) 0 else kindOf(fn.returnType),
                fn.isSusp,
            )
        r.capsList = caps
        FnGen(g, r, fn, this, cls, curT, curInst).function(fn)
        return r
    }

    fun lambda(e: IrFunctionExpression, d: Int): Int {
        val fn = e.function
        val m = top
        val c = child(fn)
        closure(d, c, capRegs(c.capsList), fn.parameters.size, fn.isSuspend, null)
        top = maxOf(m, d + 1)
        return d
    }

    private val localFns = LinkedHashMap<IrFunction, GFn>()

    private fun localFn(fn: IrFunction): GFn {
        var p: FnGen? = this
        while (p != null) {
            p.localFns[fn]?.let {
                return it
            }
            p = p.parent
        }
        val caps = g.an.free[fn].orEmpty().toList()
        val r =
            GFn(
                fn.name.asString() + "@" + f.name,
                fn.parameters.map { kindOf(it.type) } +
                    caps.map { if (it in g.an.refs) 0 else capKind(it) },
                if (fn.isSusp) 0 else kindOf(fn.returnType),
                fn.isSusp,
            )
        r.capsList = caps
        localFns[fn] = r
        FnGen(g, r, fn, this, cls, curT, curInst).function(fn)
        return r
    }

    private fun fnRef(e: IrFunctionReference, w: Int): Int {
        val fn = e.symbol.owner
        val n = fn.parameters.size
        val bound = (0 until n).filter { e.arguments.getOrNull(it) != null }
        val br = bound.map { i ->
            val t = tmp()
            val k = kindOf(fn.parameters[i].type)
            evTo(e.arguments[i]!!, t, k)
            t to k
        }
        val d = d(w)
        refClosure(
            fn,
            bound,
            br,
            d,
            (0 until e.typeArguments.size).map { e.typeArguments[it]?.let { t -> subst(t) } },
            true,
        )
        return d
    }

    private fun refClosure(
        fn: IrFunction,
        bound: List<Int>,
        br: List<Pair<Int, Int>>,
        d: Int,
        targs: List<IrType?>,
        named: Boolean,
    ) {
        val n = fn.parameters.size
        val un = (0 until n) - bound.toSet()
        val m = top
        val caps =
            if (fn.isLocalFn()) g.an.free[fn].orEmpty().toList()
            else if (fn is IrConstructor && fn.parentAsClass.isInsideCode())
                g.an.free[fn.parentAsClass].orEmpty().toList()
            else emptyList()
        val r =
            GFn(
                "ref " + fn.name,
                un.map { 0 } +
                    br.map { it.second } +
                    caps.map { if (it in g.an.refs) 0 else capKind(it) },
                0,
                fn.isSusp,
            )
        r.capsList = caps
        val x = FnGen(g, r, r, this, cls, curT, curInst)
        val un0 = un.map { x.tmp() }
        val b0 = br.map { x.tmp() }
        for (c in caps) {
            x.bindParam(c, capKind(c))
            x.vars[c] = Loc((x.vars[c] as Loc).reg, capKind(c), c in g.an.refs)
        }
        val rk =
            x.invoke(
                fn,
                targs,
                null,
                null,
                { i, dst, k ->
                    val u = un.indexOf(i)
                    if (u >= 0) x.conv(un0[u], 0, dst, k)
                    else x.conv(b0[bound.indexOf(i)], br[bound.indexOf(i)].second, dst, k)
                    true
                },
            )
        x.conv(rk.first, rk.second, rk.first, 0)
        if (fn !is IrConstructor && fn.returnType.isUnit()) x.emit(Op.RTU)
        else x.emit(Op.RTO, rk.first)
        x.finish()
        closure(d, r, br + capRegs(caps), un.size, fn.isSusp, if (named) Keys.fn(fn) else null)
        top = maxOf(m, d + 1)
    }

    private fun propRef(e: IrPropertyReference, w: Int): Int {
        val p = e.symbol.owner
        val gt = e.getter?.owner
        val n = e.arguments.size
        val bound = (0 until n).filter { e.arguments[it] != null }
        val br = bound.map { i ->
            val t = tmp()
            evTo(e.arguments[i]!!, t, 0)
            t to 0
        }
        val b = alloc(2)
        val ar = n - bound.size
        if (gt != null) refClosure(gt, bound, br, b, emptyList(), true)
        else no("property reference without getter")
        val st = e.setter?.owner
        if (st != null) refClosure(st, bound, br, b + 1, emptyList(), false)
        else emit(Op.NUL, b + 1)
        val r = d(w)
        f.add(Op.PREF)
        f.add(r)
        fix('S', p.name.asString(), f.n - 2)
        f.add(b)
        f.add(ar)
        return r
    }

    // ---- calls
    private fun ctorCall(e: IrConstructorCall, w: Int): Int {
        val fn = e.symbol.owner
        val c = fn.parentAsClass
        val nm = c.name.asString()
        if (e.type.isPrimArray() && fn.parameters.size == 1 && !g.isApp(fn)) {
            val k = kindOf((e.type as IrSimpleType).let { primElem(nm) ?: no("array $nm") })
            val i = ev(e.arguments[0]!!)
            val r = d(w)
            emit(Op.NAR, r, i, k)
            return r
        }
        if (
            fn.parameters.size == 2 &&
                nm.endsWith("Array") &&
                c.parent.let { it is IrPackageFragment && it.packageFqName.asString() == "kotlin" }
        )
            g.templates["overdub$nm(Int,fn2)"]?.let {
                return inline(it, e, w)
            }
        // The library asks an object for its class to find the serializer; objects of patch classes
        // share bridge classes (inline/OverdubJson.kt)
        if (
            nm == "SealedClassSerializer" &&
                c.kotlinFqName.asString() == "kotlinx.serialization.SealedClassSerializer"
        )
            g.templates[
                    "overdubSealed(String,KClass,Array,Array" +
                        (if (fn.parameters.size == 5) ",Array)" else ")")]
                ?.let {
                    return inline(it, e, w)
                }
        return invoke(
                fn,
                List(e.typeArguments.size) { e.typeArguments[it]?.let { t -> subst(t) } },
                null,
                { e.arguments[it] },
                { i, dst, k ->
                    val a = e.arguments[i]
                    if (a != null) {
                        evTo(a, dst, k)
                        true
                    } else false
                },
            )
            .first
    }

    private fun primElem(n: String): IrType? {
        val b = g.builtIns
        return when (n) {
            "IntArray" -> b.intType
            "LongArray" -> b.longType
            "ByteArray" -> b.byteType
            "ShortArray" -> b.shortType
            "CharArray" -> b.charType
            "BooleanArray" -> b.booleanType
            "FloatArray" -> b.floatType
            "DoubleArray" -> b.doubleType
            else -> null
        }
    }

    fun newObj(
        c: IrClass,
        ctor: IrConstructor,
        targs: Map<IrTypeParameterSymbol, IrType>,
        arg: (Int) -> IrExpression?,
    ): Int =
        newObjA(c, ctor) { i, dst, k ->
            val a = arg(i)
            if (a != null) {
                evTo(a, dst, k)
                true
            } else false
        }

    private fun newObjA(c: IrClass, ctor: IrConstructor, arg: (Int, Int, Int) -> Boolean): Int {
        val gc = g.cls(c, if (c.isInsideCode()) curT else emptyMap(), curInst)
        val o = tmp()
        emit2(Op.NEW, o, 'C', gc)
        var cc: GCls? = gc
        while (cc != null) {
            for (s in cc.caps) {
                val l = lookup(s) as? Loc ?: no("inline lambda captured by local class")
                emit(if (l.ref || l.k == 0) Op.SFO else Op.SFP, o, cc.fieldIdx[s]!!, l.reg)
            }
            cc = cc.sup
        } // a base class keeps its own copy of a captured value
        if (gc.nativeBridge != null && !gc.nativeRootArgs) {
            val b = tmp()
            emit(Op.MOVO, b, o)
            bridgeNew(gc, null, b)
            emit(Op.MOVO, o, b)
        }
        callCtorA(o, ctor, arg)
        return o
    }

    private fun GCls.allCaps(): List<Any> {
        val r = ArrayList(caps)
        var s = sup
        while (s != null) {
            r.addAll(s.caps)
            s = s.sup
        }
        return r.distinct()
    }

    private fun GCls.fieldIdx2(s: Any): Int = fieldIdx[s] ?: sup!!.fieldIdx2(s)

    fun bridgeNew(gc: GCls, superCtor: IrConstructor?, b: Int) {
        val info = g.bridgeInfo[gc.nativeBridge!!]!!
        native(
            Native(
                gc.nativeBridge!! + (superCtor?.let { "#" + Keys.fn(it) } ?: ""),
                appFileOf(info),
                "bridge",
                superCtor,
                extra = info,
            ),
            b,
        )
    }

    private fun appFileOf(i: Pair<IrClass?, List<IrClass>>): IrFile? =
        (listOfNotNull(i.first) + i.second)
            .firstOrNull { g.isApp(it) && it.visibility == DescriptorVisibilities.PRIVATE }
            ?.outerFile()
            ?: (listOfNotNull(i.first) + i.second).firstOrNull { g.isApp(it) }?.outerFile()

    fun callCtorOn(o: Int, ctor: IrConstructor, arg: (Int) -> IrExpression?) =
        callCtorA(o, ctor) { i, dst, k ->
            val a = arg(i)
            if (a != null) {
                evTo(a, dst, k)
                true
            } else false
        }

    private fun callCtorA(o: Int, ctor: IrConstructor, arg: (Int, Int, Int) -> Boolean) {
        val ps = ctor.parameters
        val cf = g.ctorFn(ctor, curT, curInst)
        val b = alloc(ps.size + 1)
        emit(Op.MOVO, b, o)
        args(ctor, b + 1, arg)
        if (ctor.parentAsClass.isInner) {
            val i = ps.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
            if (i >= 0) {
                val gc = g.cls(ctor.parentAsClass, emptyMap())
                emit(
                    Op.SFO,
                    o,
                    gc.fieldIdx[(ctor.parentAsClass.parent as IrClass).thisReceiver!!.symbol]!!,
                    b + 1 + i,
                )
            }
        }
        op(Op.CALI, 'I', cf, b)
        emit(Op.MOVO, o, b)
    }

    /**
     * Fills consecutive argument registers, evaluates default values in place. Returns the mask of
     * omitted arguments.
     */
    private fun args(fn: IrFunction, b: Int, arg: (Int, Int, Int) -> Boolean): Long {
        val ps = fn.parameters
        if (ps.size > 63 && ps.any { it.defaultValue != null })
            no("function with default arguments and more than 63 parameters")
        var mask = 0L
        val saved = LinkedHashMap<Any, Any?>()
        for (i in ps.indices) if (!arg(i, b + i, kindOf(ps[i].type))) mask = mask or (1L shl i)
        if (mask != 0L && g.isApp(fn)) {
            for (i in ps.indices) {
                saved[ps[i].symbol] = vars[ps[i].symbol]
                vars[ps[i].symbol] = Loc(b + i, kindOf(ps[i].type), false)
            }
            for (i in ps.indices) if (mask and (1L shl i) != 0L) {
                val dv = g.defaultOf(fn, i)
                val m = top
                if (dv != null) evTo(dv, b + i, kindOf(ps[i].type))
                else if (unsignedArray(ps[i].type) >= 0)
                    emit(Op.MOVO, b + i, unsigned(unsignedArray(ps[i].type), emptyList()))
                else if (ps[i].varargElementType != null) {
                    val n = tmp()
                    emit(Op.LDI, n, 0)
                    newArr(
                        b + i,
                        n,
                        if (ps[i].type.isPrimArray()) kindOf(ps[i].varargElementType!!) else 0,
                        subst(ps[i].varargElementType!!),
                    )
                } else no("missing argument ${ps[i].name} of ${fn.name}")
                top = m
            }
            for ((s, v) in saved) if (v == null) vars.remove(s) else vars[s] = v
            return 0
        }
        return mask
    }

    /** The declaration outside of any code that contains [x]. */
    private fun root(x: Any?): Any? {
        var d = x as? IrDeclaration ?: return x
        if (d is IrProperty) d = d.backingField ?: return d
        var r: IrDeclaration = d
        var p: Any? = d.parent
        while (p is IrDeclaration) {
            if (p is IrFunction || p is IrField || p is IrAnonymousInitializer) r = p
            p = p.parent
        }
        return r
    }

    /**
     * An anonymous class of another declaration whose objects the installed app may have created.
     */
    private fun foreign(c: IrClass): Boolean {
        val r = root(c)
        var x: FnGen = this
        while (x.parent != null) x = x.parent!!
        val me = root(x.node)
        if (r === me || me !is IrDeclaration || r is IrFunction && r.isInline) return false
        if (r is IrDeclaration && g.moved?.invoke(r) == true) return false
        if (cls?.ir?.let { root(it) } === r) return false
        // the constructor creates the objects of the initializers itself
        if (me is IrConstructor && (r as? IrDeclaration)?.parent === me.parent) return false
        val pr = (r as? IrField)?.correspondingPropertySymbol?.owner
        if (pr != null && pr in g.newProps) return false
        return (r as? IrDeclaration)?.parentClassOrNull?.let { !g.isInterp(it) } ?: true
    }

    /**
     * Native inline functions such as runCatching may swallow the exception that carries a `return`
     * out of [e]: look after the call and leave then.
     */
    private fun leaves(e: IrExpression?) {
        val fn = (e as? IrFunctionExpression)?.function ?: return
        for (s in g.an.free[fn].orEmpty()) if (s is Token) emit(Op.CHN, (lookup(s) as Loc).reg)
    }

    /**
     * The class whose properties have the values that this call of a library function omits. Null
     * when the library fills them in, for which the app needs a native function for exactly this
     * combination.
     */
    private fun filler(fn: IrFunction, peek: ((Int) -> IrExpression?)?): IrClass? {
        val c = fn.parentClassOrNull
        if (c == null || !fn.hasDefaultsInProperties()) return null
        if (c.isData && fn !is IrConstructor) return c
        val offered = g.offered
        if (offered == null || peek == null || g.isApp(fn)) return null
        val ps = fn.parameters
        val key = (if (fn is IrConstructor) "new:" else "call:") + Keys.fn(fn)
        val omitted =
            ps.indices.filter {
                ps[it].kind != IrParameterKind.DispatchReceiver && peek(it) == null
            }
        fun mask(l: Iterable<Int>) = l.fold(0L) { m, i -> m or (1L shl i) }
        if (
            omitted.isEmpty() ||
                offered(key + mk(mask(omitted))) ||
                fn is IrConstructor && !offered(key + mk(mask(ps.indices))) ||
                omitted.any { i ->
                    val p = c.properties.firstOrNull { it.name == ps[i].name }?.getter
                    p == null || Keys.tyFull(p.returnType) != Keys.tyFull(ps[i].type)
                }
        )
            return null
        return c
    }

    /** Puts what [from] has for the parameter [p] into [dst]. */
    private fun fill(c: IrClass, p: IrValueParameter, from: Int, dst: Int, k: Int): Boolean {
        val getter = c.properties.firstOrNull { it.name == p.name }?.getter
        if (getter?.visibility != DescriptorVisibilities.PUBLIC) return false
        val (r, rk) =
            invoke(getter, emptyList(), null, null) { _, d, _ ->
                emit(Op.MOVO, d, from)
                true
            }
        conv(r, rk, dst, k)
        return true
    }

    /** Generic call. Result register and its kind. */
    fun invoke(
        fn0: IrFunction,
        targs: List<IrType?>,
        superQ: IrClassSymbol?,
        peek: ((Int) -> IrExpression?)? = null,
        arg: (Int, Int, Int) -> Boolean,
    ): Pair<Int, Int> {
        if (fn0 is IrConstructor) {
            val c = fn0.parentAsClass
            if (g.isInterp(c)) return newObjA(c, fn0, arg) to 0
            val ps = fn0.parameters
            val b = alloc(maxOf(1, ps.size))
            if (g.extended[c]?.let { fn0 !in it.entered } == true) {
                args(fn0, b, arg)
                op(Op.CALI, 'I', g.create(fn0), b)
                return b to 0
            }
            val filler = filler(fn0, peek)
            val plain = tmp()
            if (filler != null) {
                val all = ps.indices.fold(0L) { m, i -> m or (1L shl i) }
                native(Native("new:" + Keys.fn(fn0) + mk(all), null, "new", fn0, all), plain)
            }
            val mask =
                args(fn0, b) { i, dst, k ->
                    arg(i, dst, k) || filler != null && fill(filler, ps[i], plain, dst, k)
                }
            compact(ps, mask, b)
            val te =
                if (g.jvm && c.name.asString() == "Array") targs.filterNotNull() else emptyList()
            native(
                Native(
                    "new:" +
                        Keys.fn(fn0) +
                        mk(mask) +
                        (if (te.isEmpty()) ""
                        else te.joinToString(",", "<", ">") { Keys.tyFull(it) }),
                    if (g.isApp(fn0)) fn0.outerFile() else null,
                    "new",
                    fn0,
                    mask,
                    te,
                ),
                b,
            )
            return b to 0
        }
        // Generated code (Metro DI) may call the JVM static twin of an object or companion
        // function: a declaration that is not part of its class. Use the real one.
        if (
            fn0 is IrSimpleFunction &&
                fn0.parameters.none { it.kind == IrParameterKind.DispatchReceiver }
        )
            (fn0.parent as? IrClass)
                ?.takeIf { g.isApp(fn0) && fn0 !in it.declarations }
                ?.let { p ->
                    val o = if (p.kind == ClassKind.OBJECT) p else p.companionObject()
                    val r =
                        o?.functions?.firstOrNull {
                            it.name == fn0.name &&
                                it.parameters.size == fn0.parameters.size + 1 &&
                                it.parameters[0].kind == IrParameterKind.DispatchReceiver
                        }
                    if (o != null && r != null)
                        return invoke(r, targs, null, null) { i, dst, k ->
                            if (i == 0) {
                                val x = obj(o, -1)
                                if (x != dst) emit(Op.MOVO, dst, x)
                                true
                            } else arg(i - 1, dst, k)
                        }
                }
        // A private member without a declared type can have an anonymous object as its type. That
        // object may be native while this function is interpreted, so call it through the
        // supertype.
        if (fn0 is IrSimpleFunction && superQ == null)
            fn0.parentClassOrNull?.let { ac ->
                if (ac.isInsideCode() && foreign(ac)) {
                    val o =
                        fn0.allOverridden().firstOrNull {
                            !it.parentAsClass.isInsideCode() &&
                                !it.isFakeOverride &&
                                it.visibility == DescriptorVisibilities.PUBLIC
                        }
                            ?: no(
                                "${fn0.correspondingPropertySymbol?.owner?.name ?: fn0.name} exists only in the anonymous object of ${(root(ac) as? IrDeclarationWithName)?.name}: give that declaration a type"
                            )
                    return invoke(
                        o,
                        List(o.typeParameters.size) { targs.getOrNull(it) },
                        null,
                        peek,
                        arg,
                    )
                }
            }
        val fn =
            (fn0 as IrSimpleFunction).real().let { r ->
                if (
                    !g.isApp(r) &&
                        fn0.isFakeOverride &&
                        r.parentClassOrNull?.visibility?.let {
                            it != DescriptorVisibilities.PUBLIC
                        } == true
                )
                    fn0
                else r
            }
        val ps = fn.parameters
        val rk = if (fn.isSuspend) 0 else kindOf(fn.returnType)
        val pc = fn.parentClassOrNull
        if (
            pc != null &&
                ps.firstOrNull()?.kind == IrParameterKind.DispatchReceiver &&
                g.isInterp(pc)
        ) { // method of a patch class
            val b = alloc(ps.size)
            args(fn, b, arg)
            val direct =
                superQ != null ||
                    fn.visibility == DescriptorVisibilities.PRIVATE ||
                    (fn.modality == Modality.FINAL && fn.overriddenSymbols.isEmpty()) ||
                    (pc.modality == Modality.FINAL &&
                        pc.kind != ClassKind.INTERFACE &&
                        pc.kind != ClassKind.ENUM_CLASS)
            if (direct) {
                if (fn.body == null || fn.body is IrSyntheticBody) no("call of ${fn.name}")
                op(
                    if (fn.isSuspend) Op.CALIS else Op.CALI,
                    'I',
                    g.method(
                        g.cls(pc, if (pc.isInsideCode()) curT else emptyMap(), curInst),
                        fn,
                        if (pc.isInsideCode()) curT else emptyMap(),
                        curInst,
                    ),
                    b,
                )
            } else {
                val p = f.n
                f.add(if (fn.isSuspend) Op.CALVS else Op.CALV)
                fix('K', Keys.member(fn), p)
                f.add(b)
                f.add(ps.size)
            }
            if (fn.isSuspend) needSuspend(fn.name.asString())
            return b to rk
        }
        if (fn.isLocalFn()) {
            val lf = localFn(fn)
            val n = ps.size + lf.capsList.size
            val b = alloc(maxOf(1, n))
            args(fn, b, arg)
            val cr = capRegs(lf.capsList)
            for ((i, c) in cr.withIndex()) conv(c.first, c.second, b + ps.size + i, c.second)
            op(if (fn.isSuspend) Op.CALIS else Op.CALI, 'I', lf, b)
            if (fn.isSuspend) needSuspend(fn.name.asString())
            return b to rk
        }
        val b = alloc(maxOf(1, ps.size))
        if (g.isApp(fn)) {
            args(fn, b, arg)
            if (fn in g.newMembers) {
                val t = if (superQ != null) g.function(fn) else g.virtual(fn)
                op(if (fn.isSuspend) Op.CALIS else Op.CALI, 'I', t, b)
                if (fn.isSuspend) needSuspend(fn.name.asString())
                return b to rk
            }
            if (superQ == null) {
                val p = (fn.correspondingPropertySymbol?.owner)
                if (p != null && p in g.newProps) {
                    op(Op.CALI, 'I', g.function(fn), b)
                    return b to rk
                }
                if (fn.isInline && fn.body != null) {
                    if (fn.typeParameters.any { it.isReified })
                        no("reified inline function ${fn.name} could not be inlined")
                    f.deps.add(Keys.fn(fn))
                    g.inlineDeps.add(fn)
                }
                op(if (fn.isSuspend) Op.CALNS else Op.CALN, 'F', fn, b)
                if (fn.isSuspend) needSuspend(fn.name.asString())
                return b to rk
            }
            superCall(fn, superQ, b, 0, peek?.invoke(0))
            return b to rk
        }
        if (fn.hasAnnotation(CCALL) && ps.any { it.varargElementType != null })
            no("variadic C function ${fn.name}")
        if (fn.name.asString() in setOf("staticCFunction", "typeOf"))
            no("${fn.name} needs a compile-time argument")
        // copy of a data class: an omitted value is the one that the object has
        val kept = filler(fn, peek)
        val mask =
            args(fn, b) { i, dst, k ->
                arg(i, dst, k) || i > 0 && kept != null && fill(kept, ps[i], b, dst, k)
            }
        compact(ps, mask, b)
        if (superQ != null) {
            superCall(fn, superQ, b, mask, peek?.invoke(0))
            return b to rk
        }
        protectedMember(fn, if (ps.isEmpty()) null else peek?.invoke(0)?.type)?.let {
            if (mask != 0L) no("protected ${fn.name} with default arguments")
            native(it, b)
            return b to rk
        }
        if (fn.name.asString() == "arrayOfNulls" && ps.size == 1) {
            newArr(b, b, 0, targs.single() ?: no("unknown type argument"))
            return b to 0
        }
        // the array of the arguments is already the result
        if (fn.name.asString() == "arrayOf" && ps.size == 1 && mask == 0L) return b to 0
        val reif =
            if (
                fn.typeParameters.any { it.isReified } ||
                    fn.name.asString() in
                        setOf("arrayOf", "emptyArray", "enumValues", "enumValueOf")
            )
                targs
                    .map { it ?: no("unknown type argument") }
                    .map { t ->
                        if (
                            fn.name.asString() in setOf("arrayOf", "emptyArray") &&
                                t.classifierOrNull is IrClassSymbol
                        )
                            t.classOrNull!!.starProjectedType.let { x ->
                                if (t.isMarkedNullable()) x.makeNullable() else x
                            }
                        else t
                    }
            else emptyList() // an array only knows the class of its elements
        for (t in reif) {
            val c = t.classifierOrNull
            if (c is IrTypeParameterSymbol && fn.name.asString() !in setOf("arrayOf", "emptyArray"))
                no("reified type parameter")
            if (c is IrClassSymbol && g.isInterp(c.owner))
                no("reified ${fn.name}<${c.owner.name}> with a class that only exists in the patch")
        }
        if (
            fn.name.asString() in setOf("arrayOf", "emptyArray") &&
                (reif.any { it.classifierOrNull is IrTypeParameterSymbol })
        ) {
            if (fn.name.asString() == "arrayOf") return b to 0
            if (fn.name.asString() == "emptyArray") emit(Op.LDI, b, 0)
            emit(Op.NAR, b, b, 0)
            return b to 0
        }
        // JVM only: the inliner wants the default mask of inline composables as a constant, so the
        // constant becomes part of the thunk
        val consts =
            if (g.jvm && fn.isInline && peek != null)
                ps.indices
                    .filter { ps[it].origin == IrDeclarationOrigin.MASK_FOR_DEFAULT_FUNCTION }
                    .associateWith {
                        ((peek(it) as? IrConst)?.value as? Int)
                            ?: no("dynamic default mask for inline ${fn.name}")
                    }
            else emptyMap()
        native(
            Native(
                "call:" +
                    Keys.fn(fn) +
                    mk(mask) +
                    (if (consts.isEmpty()) ""
                    else consts.entries.joinToString("", "#") { "${it.key}=${it.value};" }) +
                    (if (reif.isEmpty()) ""
                    else reif.joinToString(",", "<", ">") { Keys.tyFull(it) }),
                if (reif.any { it.classOrNull?.owner?.let { c -> g.isApp(c) } == true })
                    reif
                        .firstNotNullOf { it.classOrNull?.owner?.takeIf { c -> g.isApp(c) } }
                        .outerFile()
                else null,
                "call",
                fn,
                mask,
                reif,
                suspend = fn.isSuspend || fn.kotlinFqName.asString() == COROCTX,
                extra = consts,
            ),
            b,
        )
        if (fn.isInline && peek != null) for (i in ps.indices) leaves(peek(i))
        return b to rk
    }

    private fun mk(m: Long) = if (m == 0L) "" else "-" + m.toString(16)

    private fun compact(ps: List<IrValueParameter>, mask: Long, b: Int) {
        if (mask == 0L) return
        var j = 0
        for (i in ps.indices) if (mask and (1L shl i) == 0L) {
            if (i != j) conv(b + i, kindOf(ps[i].type), b + j, kindOf(ps[i].type))
            j++
        }
    }

    /**
     * JVM: only code inside a subclass may use a protected member of a library class, and thunks
     * live outside. Returns a thunk that goes through an accessor in the subclass, or null when the
     * member needs none.
     */
    private fun protectedMember(d: IrDeclaration, recv: IrType?, set: Boolean = false): Native? {
        val v = (d as IrDeclarationWithVisibility).visibility.name
        if (!g.jvm || g.isApp(d) || !v.startsWith("protected")) return null
        if (v == "protected_static") no("protected static member of a Java class")
        val owner = d.parentAsClass
        val key = if (d is IrFunction) Keys.fn(d) else Keys.fld(d as IrField) + if (set) "=" else ""
        var c = recv?.classOrNull?.owner?.takeIf { g.isApp(it) && it.isSubclassOf(owner) }
        var x: IrDeclaration? = cls?.ir ?: node as? IrDeclaration
        while (c == null && x != null) {
            c = (x as? IrClass)?.takeIf { it.isSubclassOf(owner) }
            x = x.parent as? IrDeclaration
        }
        if (c == null) no("protected member $key outside of a subclass")
        val susp = d is IrFunction && d.isSuspend
        val mask = if (set) 1L else 0L
        if (!g.isInterp(c))
            return Native(
                "prot:" + Keys.cls(c) + "." + key,
                c.outerFile(),
                "protA",
                d,
                mask,
                suspend = susp,
                extra = c,
            )
        val nb = g.cls(c, curT, curInst).nativeBridge ?: no("protected member $key")
        return protectedOfBridge(nb, g.bridgeInfo[nb]?.let { appFileOf(it) }, d, set)
    }

    private fun superCall(
        fn: IrSimpleFunction,
        sq: IrClassSymbol,
        b: Int,
        mask: Long,
        recv: IrExpression?,
    ) {
        val rc = (recv as? IrGetValue)?.type?.classOrNull?.owner
        if (mask != 0L) no("super call with default arguments")
        val c = cls
        if (c != null) {
            if (rc != null && c.ir != null && rc !== c.ir)
                no("super@${rc.name} inside a patch class")
            if (fn.parentAsClass.isAny()) {
                native(
                    rtn(
                        when (fn.name.asString()) {
                            "hashCode" -> "identityHash"
                            "toString" -> "identityString"
                            else -> "identityEquals"
                        }
                    ),
                    b,
                )
                return
            }
            native(
                Native(
                    "super:" + c.nativeBridge + "." + Keys.fn(fn),
                    appFileOf(g.bridgeInfo[c.nativeBridge]!!),
                    "superB",
                    fn,
                    sup = sq,
                    suspend = fn.isSuspend,
                    extra = c.nativeBridge,
                ),
                b,
            )
        } else {
            var pc = (node as? IrFunction)?.parentClassOrNull ?: no("super call outside class")
            while (pc.superTypes.none { it.classOrNull == sq } || (rc != null && pc !== rc)) pc =
                pc.parentClassOrNull ?: no("super call outside class") // super@Outer.f()
            native(
                Native(
                    "super:" + Keys.cls(pc) + "." + Keys.fn(fn),
                    pc.outerFile(),
                    "superA",
                    fn,
                    sup = sq,
                    suspend = fn.isSuspend,
                    extra = pc,
                ),
                b,
            )
        }
    }

    private fun call(e: IrCall, w: Int): Int {
        val read = ignored !== e
        val r = call0(e, w)
        val rk = r.second
        val ek = kindOf(e.type)
        // a function of type Unit leaves nothing in the register
        if (e.type.isUnit() && read) return d(w).also { emit(Op.UNT, it) }
        if (rk == ek || e.type.isNothing() || e.type.isUnit()) return r.first
        val t = d(w)
        conv(r.first, rk, t, ek)
        return t
    }

    private var tailFn: IrSimpleFunction? = null
    private var tails: Set<IrElement> = emptySet()
    private val tailTop = Label()

    /**
     * Tail call of a `tailrec` function: new argument values into the parameter registers, back to
     * the start.
     */
    private fun tailCall(e: IrCall): Pair<Int, Int> {
        val ps = tailFn!!.parameters
        val ts =
            ps.indices.map { i ->
                e.arguments[i]?.let { a ->
                    val t = tmp()
                    evTo(a, t, kindOf(ps[i].type))
                    t
                }
            }
        fun loc(i: Int) = vars[ps[i].symbol] as Loc
        for (i in ps.indices) ts[i]?.let { conv(it, loc(i).k, loc(i).reg, loc(i).k) }
        for (i in ps.indices) if (ts[i] == null)
            evTo(
                g.defaultOf(tailFn!!, i) ?: no("missing argument in tail call"),
                loc(i).reg,
                loc(i).k,
            )
        jmp(tailTop)
        return tmp() to kindOf(e.type)
    }

    private fun call0(e: IrCall, w: Int): Pair<Int, Int> {
        if (e in tails && tailFn!!.parameters.none { it.symbol in g.an.refs }) return tailCall(e)
        val fn0 = e.symbol.owner
        val n = fn0.name.asString()
        val a = e.arguments
        val pkg = (fn0.parent as? IrPackageFragment)?.packageFqName?.asString()
        val pcn = fn0.parentClassOrNull?.kotlinFqName?.asString()
        if (n == "<unsafe-coerce>") {
            val c = a[0] as? IrConst
            if (c == null) {
                val b = tmp()
                val fk = kindOf(a[0]!!.type)
                evTo(a[0]!!, b, fk)
                native(
                    Native(
                        "coerce:" + Keys.ty(a[0]!!.type) + ">" + Keys.ty(e.type),
                        null,
                        "coerce",
                        a[0]!!.type,
                        extra = e,
                    ),
                    b,
                )
                return b to kindOf(e.type)
            }
            if (c.value == null) {
                val r = d(w)
                emit(Op.NUL, r)
                return r to 0
            }
            if (e.type.classOrNull?.owner?.isValue != true)
                no("unsafe-coerce to ${Keys.ty(e.type)}")
            val b = tmp()
            native(
                Native("zero:" + Keys.ty(e.type) + "=" + c.value, null, "zero", e.type, extra = e),
                b,
            )
            return b to 0
        }
        if (pkg == "kotlin.internal.ir")
            builtin(n, e, w)?.let {
                return it
            }
        if (pkg == "androidx.compose.runtime") {
            if (n in skip) return tmp() to 0
            if (n == "isTraceInProgress") {
                val r = d(w)
                emit(Op.LDI, r, 0)
                return r to 1
            }
        }
        if (pcn != null && pcn.startsWith("kotlin.")) {
            prim(pcn, n, e, w)?.let {
                return it
            }
        }
        if (n == "invoke" && pcn != null && isFn(fn0.parentAsClass)) {
            val rc = a[0]
            val lam = (rc as? IrGetValue)?.let { vars[it.symbol] as? LamArg }
            if (lam != null)
                return inlineLambda(lam, a.drop(1).map { it!! }, w, kindOf(e.type)) to
                    kindOf(e.type)
            val b = alloc(a.size)
            for (i in a.indices) evTo(a[i]!!, b + i, 0)
            val s = fn0.isSuspend
            emit(if (s) Op.CALFS else Op.CALF, a.size - 1, b)
            if (s) needSuspend("invoke")
            return b to 0
        }
        if (pkg == "kotlin" && n == "<get-isInitialized>") {
            val a0 = a[0]
            if (a0 is IrRichPropertyReference) {
                val p = a0.reflectionTargetSymbol?.owner as? IrProperty ?: no("isInitialized")
                val c = p.parentClassOrNull
                val b = tmp()
                a0.boundValues.firstOrNull()?.let { evTo(it, b, 0) }
                if (c != null && g.isInterp(c)) {
                    val t = tmp()
                    emit(Op.GFO, t, b, g.cls(c, emptyMap()).fieldIdx[p.backingField!!.symbol]!!)
                    val z = tmp()
                    emit(Op.NUL, z)
                    val r = tmp()
                    emit(Op.EQR, r, t, z)
                    emit(Op.NOT, r, r)
                    return r to 1
                }
                if (p in g.newProps) no("isInitialized on a new property")
                g.added(p.backingField)?.let {
                    return isSet(b, it, p.backingField!!) to 1
                }
                native(Native("isinit:" + Keys.prop(p), p.outerFile(), "isinit", p.backingField), b)
                return b to 1
            }
            val pr = a0 as? IrPropertyReference ?: no("isInitialized")
            val p = pr.symbol.owner
            val c = p.parentClassOrNull
            if (c != null && g.isInterp(c)) {
                val o = ev(pr.dispatchReceiver ?: pr.arguments[0]!!)
                val t = tmp()
                emit(Op.GFO, t, o, g.cls(c, emptyMap()).fieldIdx[p.backingField!!.symbol]!!)
                val z = tmp()
                emit(Op.NUL, z)
                val r = tmp()
                emit(Op.EQR, r, t, z)
                emit(Op.NOT, r, r)
                return r to 1
            }
            val b = tmp()
            pr.arguments.firstOrNull()?.let { evTo(it!!, b, 0) }
            g.added(p.backingField)?.let {
                return isSet(b, it, p.backingField!!) to 1
            }
            native(Native("isinit:" + Keys.prop(p), p.outerFile(), "isinit", p.backingField), b)
            return b to 1
        }
        if (
            (n == "encodeToString" || n == "decodeFromString") &&
                fn0.real().let {
                    it.isInline &&
                        it.parentClassOrNull?.kotlinFqName?.asString() ==
                            "kotlinx.serialization.json.Json"
                } &&
                e.typeArguments.size == 1 &&
                appType(e.typeArguments[0]?.let { subst(it) })
        ) {
            val f =
                fn0.real().parentAsClass.functions.first {
                    it.name == fn0.name &&
                        !it.isInline &&
                        !it.isFakeOverride &&
                        it.parameters.size == 3
                }
            val s = tmp()
            val r = tmp()
            evTo(a[0]!!, r, 0)
            val x = tmp()
            evTo(a[1]!!, x, 0)
            emit(Op.MOVO, s, serializer(e.typeArguments[0]!!))
            return invoke(f, listOf(null), null, null) { i, dst, k ->
                conv(if (i == 0) r else if (i == 1) s else x, 0, dst, k)
                true
            }
        }
        g.inlineTarget(e)?.let {
            return inline(it, e, w) to kindOf(e.type)
        }
        if (fn0.isInline && fn0.body == null && !g.isApp(fn0)) {
            val t = g.templates[g.tkey(fn0)]
            if (t != null) {
                /* not inlinable at this call, use the real function */
            }
        }
        val fr = fn0.real()
        val rc = fr.parentClassOrNull
        if (
            rc != null &&
                g.isInterp(rc) &&
                rc.kind == ClassKind.ENUM_CLASS &&
                fr.body is IrSyntheticBody
        ) {
            val b = alloc(2)
            if (n == "valueOf") {
                evTo(a[0]!!, b + 1, 0)
            }
            emit2(Op.GST, b, 'V', g.enumStatic(rc))
            native(
                rtn(
                    when (n) {
                        "values" -> "enumCopy"
                        "valueOf" -> "enumByName"
                        else -> "enumList"
                    }
                ),
                b,
            )
            return b to 0
        }
        if (
            pcn != null && fn0.parentClassOrNull?.let { g.isInterp(it) } == true ||
                rc?.kotlinFqName?.asString() == "kotlin.Enum" &&
                    a.isNotEmpty() &&
                    a[0]?.type?.classOrNull?.owner?.let { g.isInterp(it) } == true
        ) {
            if (rc?.kotlinFqName?.asString() == "kotlin.Enum") {
                val o = ev(a[0]!!)
                when (n) {
                    "<get-name>" -> {
                        val r = d(w)
                        emit(Op.GFO, r, o, 0)
                        return r to 0
                    }
                    "<get-ordinal>" -> {
                        val r = d(w)
                        emit(Op.GFP, r, o, 1)
                        return r to 5
                    }
                    "compareTo" -> {
                        val p = tmp()
                        emit(Op.GFP, p, o, 1)
                        val q = ev(a[1]!!)
                        val s = tmp()
                        emit(Op.GFP, s, q, 1)
                        val r = d(w)
                        emit(Op.CMPJ, r, p, s)
                        return r to 5
                    }
                }
            }
        }
        val ta = List(e.typeArguments.size) { e.typeArguments[it]?.let { t -> subst(t) } }
        // T.toString()/hashCode()/equals on interpreted receivers go through kotlin.Any
        return invoke(
            fn0,
            ta,
            e.superQualifierSymbol,
            { a[it] },
            { i, dst, k ->
                val x = a[i]
                if (x != null) {
                    evTo(x, dst, k)
                    true
                } else false
            },
        )
    }

    private val skip =
        setOf(
            "sourceInformation",
            "sourceInformationMarkerStart",
            "sourceInformationMarkerEnd",
            "traceEventStart",
            "traceEventEnd",
        )

    private fun isFn(c: IrClass) =
        c.kotlinFqName.asString().let {
            it.startsWith("kotlin.Function") ||
                it.startsWith("kotlin.coroutines.SuspendFunction") ||
                it.startsWith("kotlin.reflect.KFunction") ||
                it.startsWith("kotlin.reflect.KSuspendFunction")
        } && c.name.asString().last().isDigit()

    private fun builtin(n: String, e: IrCall, w: Int): Pair<Int, Int>? {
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

    private fun prim(pcn: String, n: String, e: IrCall, w: Int): Pair<Int, Int>? {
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
            if (
                pcn.endsWith("Array") && pcn.count { it == '.' } == 1 && !pcn.startsWith("kotlin.U")
            ) {
                val k =
                    if (pcn == "kotlin.Array") 0
                    else kindOf(primElem(pcn.substring(7)) ?: return null)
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

    // ---- inlining
    private fun inline(t: IrSimpleFunction, e: IrFunctionAccessExpression, w: Int): Int {
        val rk = kindOf(e.type)
        val res = tmp()
        g.analyze(t, t)
        val saved = LinkedHashMap(vars)
        val sT = curT
        val sI = curInst
        val binds = ArrayList<Pair<Any, Any>>()
        val nt = LinkedHashMap<IrTypeParameterSymbol, IrType>()
        for ((i, p) in t.typeParameters.withIndex()) e.typeArguments.getOrNull(i)?.let {
            nt[p.symbol] = subst(it)
        }
        for ((i, p) in
            t.parameters.withIndex().sortedBy { if (e.arguments[it.index] != null) 0 else 1 }) {
            val a = e.arguments[i] // defaults run after all given arguments
            if (g.inlinableParam(t, i)) {
                if (a is IrFunctionExpression) {
                    binds.add(p.symbol to LamArg(a, saved, sT))
                    continue
                }
                if (a is IrGetValue && vars[a.symbol] is LamArg) {
                    binds.add(p.symbol to vars[a.symbol]!!)
                    continue
                }
            }
            val k = kindOf(p.type)
            val r = tmp()
            if (a != null) evTo(a, r, k)
            else if (p.defaultValue != null) {
                for ((s, l) in binds) vars[s] = l
                if (p.defaultValue!!.expression is IrFunctionExpression && g.inlinableParam(t, i)) {
                    binds.add(
                        p.symbol to
                            LamArg(
                                p.defaultValue!!.expression as IrFunctionExpression,
                                LinkedHashMap(vars),
                                nt,
                            )
                    )
                    continue
                }
                evTo(p.defaultValue!!.expression, r, k)
            } else if (p.varargElementType != null) {
                val z = tmp()
                emit(Op.LDI, z, 0)
                newArr(
                    r,
                    z,
                    if (p.type.isPrimArray()) kindOf(p.varargElementType!!) else 0,
                    subst(p.varargElementType!!),
                )
            } else no("inline argument missing")
            binds.add(
                p.symbol to
                    (if (p.symbol in g.an.refs) {
                        val q = tmp()
                        emit(Op.NREF, q)
                        emit(if (k == 0) Op.RSO else Op.RSP, q, r)
                        Loc(q, k, true)
                    } else Loc(r, k, false))
            )
        }
        for ((s, l) in binds) vars[s] = l
        curT = sT + nt
        curInst = Any()
        val end = Label()
        val old = targets[t.symbol]
        targets[t.symbol] = Target(if (e.type.isUnit()) -1 else res, rk, end, tries.size, true)
        val stk = tokenIf(t)
        when (val b = t.body!!) {
            is IrBlockBody -> for (s in b.statements) stmt(s)
            is IrExpressionBody ->
                if (e.type.isUnit()) effect(b.expression) else evTo(b.expression, res, rk)
            else -> no("inline body")
        }
        mark(end)
        if (old == null) targets.remove(t.symbol) else targets[t.symbol] = old
        vars = saved
        curT = sT
        curInst = sI
        if (e.type.isUnit()) emit(Op.UNT, res)
        top = maxOf(top, res + 1)
        return res
    }

    private fun tokenIf(t: IrSimpleFunction) {
        if (t in g.an.nlrNodes) no("non-local return inside an inlined body of ${t.name}")
    }

    private fun inlineLambda(l: LamArg, args: List<IrExpression>, w: Int, rk: Int): Int {
        val fn = l.e.function
        val res = tmp()
        val regs = args.mapIndexed { i, a ->
            val k = kindOf(fn.parameters[i].type)
            val r = tmp()
            evTo(a, r, k)
            r to k
        }
        val saved = vars
        val sT = curT
        val sI = curInst
        vars = LinkedHashMap(l.vars)
        curT = l.tsub
        for ((i, p) in fn.parameters.withIndex()) vars[p.symbol] =
            if (p.symbol in g.an.refs) {
                val q = tmp()
                emit(Op.NREF, q)
                emit(if (regs[i].second == 0) Op.RSO else Op.RSP, q, regs[i].first)
                Loc(q, regs[i].second, true)
            } else Loc(regs[i].first, regs[i].second, false)
        val end = Label()
        val old = targets[fn.symbol]
        val unit = fn.returnType.isUnit()
        targets[fn.symbol] = Target(if (unit) -1 else res, rk, end, tries.size, true)
        for (s in (fn.body as IrBlockBody).statements) stmt(s)
        mark(end)
        if (old == null) targets.remove(fn.symbol) else targets[fn.symbol] = old
        vars = saved
        curT = sT
        curInst = sI
        if (unit && rk == 0) emit(Op.UNT, res)
        return res
    }

    // ---- for loops over ranges and arrays without iterator objects
    private fun forLoop(e: IrContainerExpression): Boolean {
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
                else if (
                    n.startsWith("kotlin.") && n.endsWith("Array") && !n.startsWith("kotlin.U")
                )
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

    // ---- constructors of patch classes: fn(this, params...) returns this
    fun ctor(c: IrConstructor) {
        val k = c.parentAsClass
        ctorOf = k
        thisReg = tmp()
        vars[k.thisReceiver!!.symbol] = Loc(thisReg, 0, false)
        for (p in c.parameters) bindParam(p.symbol, kindOf(p.type))
        start()
        withNlr {
            for (s in (c.body as? IrBlockBody)?.statements.orEmpty()) {
                val m = top
                when {
                    s is IrDelegatingConstructorCall -> delegating(s, k)
                    s is IrEnumConstructorCall -> delegating(s, k)
                    s is IrInstanceInitializerCall -> {
                        for (d in k.declarations) when (d) {
                            is IrProperty -> d.backingField?.let { fieldInit(it, k) }
                            is IrField -> fieldInit(d, k)
                            is IrAnonymousInitializer -> for (x in d.body.statements) stmt(x)
                            else -> {}
                        }
                    }
                    else -> stmt(s)
                }
                if (s !is IrVariable) top = m
            }
            emit(Op.RTO, thisReg)
        }
        finish()
    }

    /** Calls [fn] with the parameters of this function and returns its result. */
    fun pass(fn: IrSimpleFunction) {
        val (v, k) =
            invoke(fn, List(fn.typeParameters.size) { null }, null, null) { i, dst, to ->
                conv(i, f.pk[i], dst, to)
                true
            }
        val r = tmp()
        conv(v, k, r, f.ret)
        emit(if (f.ret == 0) Op.RTO else Op.RTP, r)
    }

    fun virtual(fn: IrSimpleFunction, versions: List<Pair<IrClass, IrSimpleFunction>>) {
        val pk = f.pk
        for (i in pk) tmp()
        val b = alloc(pk.size)
        fun ret() = emit(if (f.ret == 0) Op.RTO else Op.RTP, b)
        val t = tmp()
        emit(Op.MOVO, t, 0)
        native(rtn("ofPatch"), t)
        val native = Label()
        jmp(native, Op.JZ, t)
        for (i in pk.indices) conv(i, pk[i], b + i, pk[i])
        val p = f.n
        f.add(if (fn.isSuspend) Op.CALVS else Op.CALV)
        fix('K', Keys.member(fn), p)
        f.add(b)
        f.add(pk.size)
        ret()
        mark(native)
        for ((c, v) in versions) {
            val next = Label()
            if (c !== fn.parent) {
                emit(Op.MOVO, t, 0)
                native(Native("is:" + Keys.cls(c), c.outerFile(), "is", c), t)
                jmp(next, Op.JZ, t)
            }
            if (v !in g.newMembers) pass(v)
            else {
                for (i in pk.indices) conv(i, pk[i], b + i, kindOf(v.parameters[i].type))
                op(if (v.isSuspend) Op.CALIS else Op.CALI, 'I', g.function(v), b)
                conv(b, if (v.isSuspend) 0 else kindOf(v.returnType), b, f.ret)
                ret()
            }
            mark(next)
        }
        emitErr(4, "an object of native code has no ${fn.name}")
        finish()
    }

    // ---- constructors of native classes
    fun ctorInit(c: IrConstructor) {
        val k = c.parentAsClass
        initClass = k
        thisReg = tmp()
        vars[k.thisReceiver!!.symbol] = Loc(thisReg, 0, false)
        for (p in c.parameters) bindParam(p.symbol, kindOf(p.type))
        start()
        withNlr {
            for (s in (c.body as IrBlockBody).statements) {
                val m = top
                when (s) {
                    is IrDelegatingConstructorCall ->
                        g.extended[k]
                            ?.takeIf { it.added.isNotEmpty() && s.symbol.owner.parent !== k }
                            ?.let {
                                val b = alloc(2)
                                emit(Op.MOVO, b, thisReg)
                                emit2(Op.NEW, b + 1, 'C', g.addedCls(it))
                                native(Native("sx:" + Keys.cls(k), k.outerFile(), "sx", k), b)
                            }
                    is IrInstanceInitializerCall ->
                        for (d in k.declarations) when (d) {
                            is IrProperty -> d.backingField?.let { nativeFieldInit(it) }
                            is IrField -> nativeFieldInit(d)
                            is IrAnonymousInitializer -> for (x in d.body.statements) stmt(x)
                            else -> {}
                        }
                    else -> stmt(s)
                }
                if (s !is IrVariable) top = m
            }
            emit(Op.RTU)
        }
        finish()
    }

    private fun nativeFieldInit(fl: IrField) {
        val i = fl.initializer?.expression ?: return
        if (fl.isEmptyAtFirst(native = g.added(fl) == null)) return
        if (fl.isStatic || fl.correspondingPropertySymbol?.owner?.isConst == true) return
        val k = kindOf(fl.type)
        val b = alloc(2)
        emit(Op.MOVO, b, thisReg)
        evTo(i, b + 1, k)
        val x = g.added(fl)
        if (x != null) setAdded(b, x, fl, b + 1)
        else native(Native("sf:" + Keys.fld(fl), fl.outerFile(), "sf", fl), b)
    }

    fun create(c: IrConstructor) {
        val k = c.parentAsClass
        initClass = k
        val ps = c.parameters.map { bindParam(it.symbol, kindOf(it.type)) }
        start()
        thisReg = tmp()
        vars[k.thisReceiver!!.symbol] = Loc(thisReg, 0, false)
        withNlr {
            val s = c.delegation() ?: no("${k.name} has a constructor without a super call")
            val t = s.symbol.owner
            val arg = { i: Int, dst: Int, kk: Int ->
                s.arguments[i]?.let { evTo(it, dst, kk) } != null
            }
            val o =
                if (t.parent === k) invoke(t, emptyList(), null, null, arg).first
                else {
                    val b = alloc(maxOf(1, t.parameters.size))
                    val mask = args(t, b, arg)
                    compact(t.parameters, mask, b)
                    native(created(k, t, mask), b)
                    b
                }
            emit(Op.MOVO, thisReg, o)
            val b = alloc(ps.size + 1)
            emit(Op.MOVO, b, thisReg)
            for ((i, p) in c.parameters.withIndex()) kindOf(p.type).let {
                conv(ps[i], it, b + 1 + i, it)
            }
            op(Op.CALI, 'I', g.ctorInit(c), b)
            emit(Op.RTO, thisReg)
        }
        finish()
    }

    private fun fieldInit(fl: IrField, k: IrClass) {
        val i = fl.initializer?.expression ?: return
        if (fl.isEmptyAtFirst(native = false)) return
        val t = tmp()
        val kk = kindOf(fl.type)
        evTo(i, t, kk)
        emit(
            if (kk == 0) Op.SFO else Op.SFP,
            thisReg,
            g.cls(k, curT, curInst).fieldIdx[fl.symbol]!!,
            t,
        )
    }

    private fun delegating(s: IrFunctionAccessExpression, k: IrClass) {
        val t = s.symbol.owner as IrConstructor
        val tc = t.parentAsClass
        val gc = g.cls(k, curT, curInst)
        if (tc.isAny() || tc.kotlinFqName.asString() == "kotlin.Enum") return
        if (g.isInterp(tc)) callCtorOn(thisReg, t) { s.arguments.getOrNull(it) }
        else {
            val ps = t.parameters
            val b = alloc(ps.size + 1)
            emit(Op.MOVO, b, thisReg)
            val mask =
                args(t, b + 1) { i, dst, kk ->
                    val a = s.arguments[i]
                    if (a != null) {
                        evTo(a, dst, kk)
                        true
                    } else false
                }
            if (mask != 0L) {
                compact(ps, mask, b + 1)
            }
            val info = g.bridgeInfo[gc.nativeBridge!!]!!
            native(
                Native(
                    gc.nativeBridge!! + "#" + Keys.fn(t) + mk(mask),
                    appFileOf(info),
                    "bridge",
                    t,
                    mask,
                    extra = info,
                ),
                b,
            )
            emit(Op.MOVO, thisReg, b)
        }
        if (k.kind == ClassKind.OBJECT && !k.isInsideCode())
            fix1(Op.SST, 'V', g.objStatic(k), thisReg)
    }
}

private val UNSIGNED_ARRAYS =
    listOf("kotlin.UByteArray", "kotlin.UShortArray", "kotlin.UIntArray", "kotlin.ULongArray")

private val CCALL = org.jetbrains.kotlin.name.FqName("kotlinx.cinterop.internal.CCall")

fun Gen.ctorFn(c: IrConstructor, ts: Map<IrTypeParameterSymbol, IrType>, inst: Any): GFn {
    val local = c.parentAsClass.isInsideCode() && ts.isNotEmpty()
    return methodFns.getOrPut(if (local) inst to c else c) {
        val g = GFn(Keys.fn(c), listOf(0) + c.parameters.map { kindOf(it.type) }, 0, false)
        if (!c.parentAsClass.isInsideCode()) analyze(c.parentAsClass, c.parentAsClass)
        val k = cls(c.parentAsClass, if (local) ts else emptyMap(), inst)
        gen(g) { FnGen(this, g, c, null, k, if (local) ts else emptyMap(), inst).ctor(c) }
        g
    }
}

/** Creates an object of [c] and calls only the constructor [sup] of its base class. */
fun created(c: IrClass, sup: IrConstructor, mask: Long) =
    Native(
        "raw:" + Keys.cls(c) + "#" + Keys.fn(sup) + if (mask == 0L) "" else "-" + mask.toString(16),
        c.outerFile(),
        "raw",
        c,
        mask,
        extra = sup,
    )

/** What creates the object for this constructor; null if another constructor of its class does. */
fun IrConstructor.creation(isApp: (IrDeclaration) -> Boolean): Native? {
    val d = delegation() ?: return null
    val sup = d.symbol.owner
    if (sup.parent === parent) return null
    // default values of the app are evaluated in the patch, those of libraries in the library
    var mask = 0L
    if (!isApp(sup))
        for (i in sup.parameters.indices) if (d.arguments[i] == null) mask = mask or (1L shl i)
    return created(parentAsClass, sup, mask)
}

private val SYNCHRONIZED = org.jetbrains.kotlin.name.FqName("kotlin.jvm.Synchronized")

/** Access to a protected library member of a patch class, through its bridge class. */
fun protectedOfBridge(bridge: String, file: IrFile?, d: IrDeclaration, set: Boolean) =
    Native(
        "prot:" +
            bridge +
            "." +
            if (d is IrFunction) Keys.fn(d) else Keys.fld(d as IrField) + if (set) "=" else "",
        file,
        "protB",
        d,
        if (set) 1 else 0,
        suspend = d is IrFunction && d.isSuspend,
        extra = bridge,
    )
