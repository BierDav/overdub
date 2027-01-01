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

private val SYNCHRONIZED = org.jetbrains.kotlin.name.FqName("kotlin.jvm.Synchronized")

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
    internal var tries = ArrayList<TryCtx>()
    internal var targets = LinkedHashMap<IrSymbol, Target>()
    internal val loops = LinkedHashMap<IrLoop, LoopT>()

    internal val nts = LinkedHashMap<Any, NT>()
    private var tokenReg = -1
    internal var ctorOf: IrClass? = null

    /** The `vararg` that the next argument is for. */
    internal var varargOf: IrValueParameter? = null
    internal val caps = ArrayList<Any>()

    // ---- emission
    fun emit(op: Int, vararg a: Int) {
        f.add(op)
        for (x in a) f.add(x)
    }

    internal fun fix(kind: Char, v: Any, op: Int) {
        f.fixes.add(Fix(f.n, kind, v, op))
        f.add(-1)
    }

    /** The arguments of calls, by position. */
    private val arguments = Arguments()

    /**
     * @param isGiven false for arguments that are not there, because the function never reads them
     */
    fun op(op: Int, kind: Char, v: Any, b: Int, isGiven: (Int) -> Boolean = { true }) {
        val p = f.n
        when (v) {
            is GFn -> arguments.exact[p] = objects(b, v.pk, isGiven)
            is IrFunction ->
                arguments.exact[p] = objects(b, v.parameters.map { kindOf(it.type) }, isGiven)
            else -> arguments.atMost[p] = maxOf(top, b + 1)
        }
        f.add(op)
        fix(kind, v, p)
        f.add(b)
    }

    private fun objects(b: Int, kinds: List<Int>, isGiven: (Int) -> Boolean = { true }) =
        kinds.indices.filter { kinds[it] == 0 && isGiven(it) }.map { b + it }.toIntArray()

    /** The next instruction reads registers of these [kinds] from [b] on. */
    fun reads(b: Int, kinds: List<Int>) {
        arguments.exact[f.n] = objects(b, kinds)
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

    // ---- places in the source, for crash reports
    /** Where the code comes from. Null inside of a copied inline function: the call counts then. */
    internal var source: IrFileEntry? = null

    private fun startsAt(d: IrDeclaration) {
        val file = d.outerFile()?.fileEntry ?: return
        if (d.startOffset < 0) return
        source = file
        f.file = file.name.substringAfterLast('/')
        f.firstLine = file.getLineNumber(d.startOffset) + 1
    }

    private inline fun <T> at(e: IrElement, generate: () -> T): T {
        val before = f.line
        source
            ?.takeIf { e.startOffset >= 0 }
            ?.let {
                f.line = it.getLineNumber(e.startOffset) + 1 - f.firstLine
            }
        return generate().also { f.line = before }
    }

    /**
     * For code of another function, maybe of another file: a crash in there is one in the line with
     * the call.
     */
    internal inline fun fromElsewhere(generate: () -> Unit) {
        val file = source
        source = null
        generate()
        source = file
    }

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
        val at = f.n
        op(if (n.suspend) Op.CALNS else Op.CALN, 'N', n.key, b)
        f.fixes.last().owner = n.owner
        n.arguments?.let { arguments.atMost[at] = b + it }
        if (n.suspend) needSuspend(n.key)
    }

    internal fun needSuspend(w: String) {
        if (!f.suspend)
            no("suspend call inside an inline lambda that is not inlined by the patch compiler: $w")
    }

    fun finish() {
        val jumps = labels.flatMapTo(HashSet()) { it.uses }
        for (l in labels) for (u in l.uses) f.code[u] = l.pos
        dropDeadReferences(jumps, arguments)
        f.code = f.code.copyOf(f.n)
    }

    init {
        val d = node as? IrDeclaration
        if (d != null) startsAt(d)
    }

    // ---- entry points
    /** Parameters with lambdas that suspend, see [Gen.suspending]. */
    internal var suspending: Set<Any> = emptySet()

    fun bindParam(s: Any, k: Int): Int {
        val r = tmp()
        vars[s] = if (s in suspending) SuspArg(r) else Loc(r, k, false)
        return r
    }

    fun start() {
        for ((s, l) in vars.entries.toList()) {
            if (l is Loc && s in g.an.refs && !l.ref) {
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

    internal fun ret(r: Int, k: Int) {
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
            val r = bindParam(c, capKind(c))
            if (c !in suspending) vars[c] = Loc(r, capKind(c), c in g.an.refs)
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

    internal fun capKind(c: Any) =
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

    internal fun emitErr(k: Int, s: String?) {
        if (s == null) emit(Op.ERR, k, -1)
        else {
            val p = f.n
            f.add(Op.ERR)
            f.add(k)
            fix('S', s, p)
        }
    }

    // ---- variables
    internal fun lookup(s: Any): Any {
        vars[s]?.let {
            return it
        }
        return lookupThis(s)
            ?: no(
                if (s is Token) "a return or jump out of a lambda in ${f.name}"
                else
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
        noRealEnum(s.owner.name, s.owner.type, e)
        if (l.ref) {
            val m = top
            val t = tmp()
            evTo(e, t, l.k)
            emit(if (l.k == 0) Op.RSO else Op.RSP, l.reg, t)
            top = m
        } else evTo(e, l.reg, l.k)
    }

    private fun declare(v: IrVariable) {
        if (!isSeenThrough(v)) noRealEnum(v.name, v.type, v.initializer)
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
    fun stmt(s: IrStatement): Unit =
        at(s) {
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
                        return@at stmt(s.argument)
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

    internal fun scoped(b: () -> Unit) {
        val m = top
        b()
        top = m
    }

    /** The expression whose value nobody reads. */
    internal var ignored: IrExpression? = null

    fun effect(e: IrExpression): Unit =
        at(e) {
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
                    if (e.origin == IrStatementOrigin.FOR_LOOP && forLoop(e)) return@at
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

    internal fun d(want: Int) = if (want >= 0) want else tmp()

    /** Evaluates into some register, in the kind of e.type. */
    fun ev(e: IrExpression, w: Int = -1): Int = at(e) { evaluate(e, w) }

    private fun evaluate(e: IrExpression, w: Int): Int =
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
                else if (l is SuspArg)
                    no("a lambda that suspends goes through several inline functions")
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
                if (Keys.isOfUpdate(t, inCode = true))
                    no("the class of an array of something that exists only in the update")
                val b = tmp()
                // for the JVM, each type of array has a class of its own
                val name = if (g.jvm || g.clr) Keys.element(t) else Keys.ty(t)
                native(Native("kcls:$name", c.fileIfApp(), "kcls", t), b)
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

    internal fun IrClass.fileIfApp() = if (g.isApp(this)) outerFile() else null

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

    internal fun long(r: Int, v: Long) = emit2(Op.LDJ, r, 'L', v)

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

    internal fun obj(c: IrClass, w: Int): Int {
        if (c.kotlinFqName.asString() == "kotlin.Unit") return d(w).also { emit(Op.UNT, it) }
        if (g.isInterp(c)) return d(w).also { emit2(Op.GST, it, 'V', g.objStatic(c)) }
        val b = tmp()
        native(Native("obj:" + Keys.cls(c), c.fileIfApp(), "obj", c), b)
        return b
    }

    // ---- lambdas and references
    internal val localFns = LinkedHashMap<IrFunction, GFn>()

    internal var tailFn: IrSimpleFunction? = null
    internal var tails: Set<IrElement> = emptySet()
    internal val tailTop = Label()
}
