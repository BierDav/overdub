@file:Suppress("NOTHING_TO_INLINE", "UNCHECKED_CAST")

package at.quickme.overdub

import at.quickme.overdub.op.Op
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.*
import kotlin.jvm.JvmField

internal class Frame(
    @JvmField val fn: Fn,
    @JvmField val o: Array<Any?>,
    @JvmField val p: LongArray,
) {
    @JvmField var pc = 0
    @JvmField var ro: Any? = null
    @JvmField var rp = 0L
    /**
     * Calls between interpreted functions are linked here and not on the native stack: `up` =
     * caller, `cur` (only in the frame native code entered) = running frame, `bx` = the caller
     * wants a boxed result.
     */
    @JvmField var up: Frame? = null
    @JvmField var cur: Frame? = null
    @JvmField var depth = 0
    @JvmField var bx = false
    @JvmField var comp: Continuation<Any?>? = null
    @JvmField var sreg = 0
    @JvmField var next = 0
    private var ic: FrameCont? = null

    fun cont(): FrameCont = ic ?: FrameCont(this, comp!!).also { ic = it }
}

/** A suspended interpreter frame is just the frame: registers and pc. */
internal class FrameCont(val f: Frame, val comp: Continuation<Any?>) : Continuation<Any?> {
    override val context: CoroutineContext
        get() = comp.context

    override fun resumeWith(result: Result<Any?>) {
        val st: Int
        try {
            val e = result.exceptionOrNull()
            if (e == null) {
                f.o[f.sreg] = result.getOrNull()
                f.pc = f.next
                st = Interp.run(f)
            } else st = Interp.runThrow(f, e)
        } catch (t: Throwable) {
            comp.resumeWith(Result.failure(t))
            return
        }
        if (st == 0) comp.resumeWith(Result.success(f.ro))
    }
}

internal object Interp {
    @JvmField var calls = 0L

    fun box(k: Int, v: Long): Any =
        when (k) {
            1 -> v != 0L
            2 -> v.toByte()
            3 -> v.toShort()
            4 -> v.toInt().toChar()
            5 -> v.toInt()
            6 -> v
            7 -> Float.fromBits(v.toInt())
            else -> Double.fromBits(v)
        }

    fun unbox(k: Int, v: Any?): Long =
        when (k) {
            1 -> if (v as Boolean) 1L else 0L
            2 -> (v as Byte).toLong()
            3 -> (v as Short).toLong()
            4 -> (v as Char).code.toLong()
            5 -> (v as Int).toLong()
            6 -> v as Long
            7 -> (v as Float).toRawBits().toLong()
            else -> (v as Double).toRawBits()
        }

    fun frame(fn: Fn, a: Array<Any?>, co: Array<Any?>?, cp: LongArray?): Frame {
        val o = arrayOfNulls<Any?>(fn.nregs)
        val p = LongArray(fn.nregs)
        val n = a.size
        if (fn.allRef) for (i in 0 until n) o[i] = a[i]
        else {
            val pk = fn.pk
            for (i in 0 until n) {
                val k = pk[i].toInt()
                if (k == 0) o[i] = a[i] else p[i] = unbox(k, a[i])
            }
        }
        if (co != null) for (i in co.indices) o[n + i] = co[i]
        if (cp != null) for (i in cp.indices) p[n + i] = cp[i]
        return Frame(fn, o, p)
    }

    fun result(f: Frame): Any? {
        val r = f.fn.ret
        return if (r == 0) f.ro else box(r, f.rp)
    }

    fun invokeA(fn: Fn, a: Array<Any?>): Any? {
        val f = frame(fn, a, null, null)
        run(f)
        return result(f)
    }

    fun invoke(fn: Fn, vararg a: Any?): Any? {
        val f = frame(fn, arrayOf(*a), null, null)
        run(f)
        return result(f)
    }

    fun clo(c: Clo, a: Array<Any?>): Any? {
        val f = frame(c.fn, a, c.co, c.cp)
        run(f)
        return result(f)
    }

    fun startS(
        fn: Fn,
        a: Array<Any?>,
        co: Array<Any?>?,
        cp: LongArray?,
        c: Continuation<Any?>,
    ): Any? {
        val f = frame(fn, a, co, cp)
        f.comp = c
        return if (run(f) == 0) f.ro else COROUTINE_SUSPENDED
    }

    /** Prints the interpreted call chain of every exception that leaves a patched function. */
    @JvmField var debug = false

    /** Every way from native code into the interpreter comes through here. */
    fun run(f: Frame): Int {
        if (stackLow()) throw stackOverflow()
        if (debug) calls++
        f.cur = f
        if (runCompiled(f)) return 0
        return if (f.fn.sync) monitor(f.o[0]!!) { loop(f) } else loop(f)
    }

    /**
     * A monitor belongs to a native stack frame, so a synchronized function does not run in the
     * loop of its caller. The caller continues after its call instruction.
     */
    private fun callSync(f: Frame, nf: Frame, b: Int): Frame {
        run(nf)
        if (nf.bx) f.o[b] = result(nf)
        else {
            f.o[b] = nf.ro
            f.p[b] = nf.rp
        }
        f.pc += if (f.fn.code[f.pc] == Op.CALV) 4 else 3
        return f
    }

    private fun loop(f: Frame): Int {
        while (true) try {
            return exec(f)
        } catch (t: Throwable) {
            unwind(f, t)
        }
    }

    fun runThrow(f: Frame, e: Throwable): Int {
        f.cur = f
        unwind(f, e)
        return loop(f)
    }

    /**
     * Finds the handler, from the running frame up to the one native code entered. Native code can
     * swallow a return or jump out of a lambda, so only then its token remembers that it is still
     * on the way. A handler goes on with it by throwing it again.
     */
    private fun unwind(root: Frame, t: Throwable) {
        var g = root.cur!!
        val leaving = (t as? NLR)?.token as? Ref
        while (true) {
            val h = g.fn.handlers
            val pc = g.pc
            var i = 0
            while (i < h.size) {
                if (pc >= h[i] && pc < h[i + 1]) {
                    g.pc = h[i + 2]
                    g.o[h[i + 3]] = t
                    root.cur = g
                    leaving?.p = 0L
                    return
                }
                i += 4
            }
            if (debug)
                println(
                    "OVERDUB-DEBUG ${t::class.simpleName}: ${t.message} in ${g.fn.name} pc=${g.pc} code=${g.fn.code.drop(g.pc).take(8)}"
                )
            if (g === root) {
                if (t is NLR) leaving?.p = t.target + 1L
                CrashTrace.leaves(t, root)
                throw t
            }
            g = g.up!!
        }
    }

    /**
     * More levels than native code has with a normal stack; endless recursion must end before
     * memory does.
     */
    const val MAX_DEPTH = 100_000

    private fun enter(root: Frame, f: Frame, nf: Frame): Frame {
        val d = f.depth + 1
        if (d > MAX_DEPTH) throw stackOverflow()
        if (debug) calls++
        nf.depth = d
        nf.up = f
        root.cur = nf
        return nf
    }

    private fun push(root: Frame, f: Frame, fn: Fn, b: Int): Frame {
        val n = fn.pk.size
        val no = arrayOfNulls<Any?>(fn.nregs)
        val np = LongArray(fn.nregs)
        val o = f.o
        val p = f.p
        for (i in 0 until n) {
            no[i] = o[b + i]
            np[i] = p[b + i]
        }
        if (fn.sync) return callSync(f, Frame(fn, no, np), b)
        return enter(root, f, Frame(fn, no, np))
    }

    private fun pushClo(root: Frame, f: Frame, c: Clo, n: Int, b: Int): Frame {
        val fn = c.fn
        val no = arrayOfNulls<Any?>(fn.nregs)
        val np = LongArray(fn.nregs)
        val pk = fn.pk
        val o = f.o
        for (i in 0 until n) {
            val k = pk[i].toInt()
            if (k == 0) no[i] = o[b + 1 + i] else np[i] = unbox(k, o[b + 1 + i])
        }
        val co = c.co
        val cp = c.cp
        for (i in co.indices) {
            no[n + i] = co[i]
            np[n + i] = cp[i]
        }
        val nf = Frame(fn, no, np)
        nf.bx = true
        return enter(root, f, nf)
    }

    /**
     * Return into the calling frame, which still stands at its call instruction (CALV has four
     * words, CALI and CALF three).
     */
    private fun pop(root: Frame, f: Frame): Frame {
        val u = f.up!!
        val c = u.fn.code
        val pc = u.pc
        val b = c[pc + 2]
        if (f.bx) u.o[b] = result(f)
        else {
            u.o[b] = f.ro
            u.p[b] = f.rp
        }
        u.pc = pc + (if (c[pc] == Op.CALV) 4 else 3)
        root.cur = u
        return u
    }

    inline fun h(x: Any?): IO = if (x is IO) x else (x as IObj).overdubH()

    /** Class numbers are only valid inside one patch. */
    private fun sub(x: IO, m: Module, i: Int): Boolean = x.m === m && x.c.supers[i]

    fun alloc(m: Module, i: Int): IO {
        val c = m.classes[i]
        return if (c.flags and 2 != 0) newEntry(c, m)
        else if (c.flags and 1 != 0) IOC(c, m) else IO(c, m)
    }

    fun cce(v: Any?, n: String): Nothing =
        throw if (v == null) NullPointerException("null cannot be cast to non-null type $n")
        else
            ClassCastException(
                "class ${if (v is IObj) v.overdubH().c.qn else v::class.simpleName} cannot be cast to class ${n.removeSuffix("'")}"
            )

    fun conv(code: Int, v: Long): Long {
        val from = code shr 4
        val to = code and 15
        return when (from) {
            7 -> {
                val x = Float.fromBits(v.toInt())
                when (to) {
                    5 -> x.toInt().toLong()
                    6 -> x.toLong()
                    8 -> x.toDouble().toRawBits()
                    7 -> v
                    else -> narrow(to, x.toInt().toLong())
                }
            }
            8 -> {
                val x = Double.fromBits(v)
                when (to) {
                    5 -> x.toInt().toLong()
                    6 -> x.toLong()
                    7 -> x.toFloat().toRawBits().toLong()
                    8 -> v
                    else -> narrow(to, x.toInt().toLong())
                }
            }
            6 ->
                when (to) {
                    7 -> v.toFloat().toRawBits().toLong()
                    8 -> v.toDouble().toRawBits()
                    else -> narrow(to, v)
                }
            else ->
                when (to) {
                    7 -> v.toInt().toFloat().toRawBits().toLong()
                    8 -> v.toInt().toDouble().toRawBits()
                    else -> narrow(to, v)
                }
        }
    }

    private fun narrow(to: Int, v: Long): Long =
        when (to) {
            2 -> v.toByte().toLong()
            3 -> v.toShort().toLong()
            4 -> v.toInt().toChar().code.toLong()
            5 -> v.toInt().toLong()
            else -> v
        }

    fun aget(k: Int, a: Any?, i: Int): Long =
        when (k) {
            1 -> if ((a as BooleanArray)[i]) 1L else 0L
            2 -> (a as ByteArray)[i].toLong()
            3 -> (a as ShortArray)[i].toLong()
            4 -> (a as CharArray)[i].code.toLong()
            5 -> (a as IntArray)[i].toLong()
            6 -> (a as LongArray)[i]
            7 -> (a as FloatArray)[i].toRawBits().toLong()
            else -> (a as DoubleArray)[i].toRawBits()
        }

    fun aset(k: Int, a: Any?, i: Int, v: Long) {
        when (k) {
            1 -> (a as BooleanArray)[i] = v != 0L
            2 -> (a as ByteArray)[i] = v.toByte()
            3 -> (a as ShortArray)[i] = v.toShort()
            4 -> (a as CharArray)[i] = v.toInt().toChar()
            5 -> (a as IntArray)[i] = v.toInt()
            6 -> (a as LongArray)[i] = v
            7 -> (a as FloatArray)[i] = Float.fromBits(v.toInt())
            else -> (a as DoubleArray)[i] = Double.fromBits(v)
        }
    }

    fun alen(a: Any?): Int =
        when (a) {
            is Array<*> -> a.size
            is IntArray -> a.size
            is DoubleArray -> a.size
            is LongArray -> a.size
            is FloatArray -> a.size
            is ByteArray -> a.size
            is CharArray -> a.size
            is BooleanArray -> a.size
            is ShortArray -> a.size
            null -> throw NullPointerException()
            else -> throw ClassCastException("not an array")
        }

    fun newArr(k: Int, n: Int): Any =
        when (k) {
            1 -> BooleanArray(n)
            2 -> ByteArray(n)
            3 -> ShortArray(n)
            4 -> CharArray(n)
            5 -> IntArray(n)
            6 -> LongArray(n)
            7 -> FloatArray(n)
            8 -> DoubleArray(n)
            else -> arrayOfNulls<Any?>(n)
        }

    fun err(k: Int, s: String?): Nothing =
        throw when (k) {
            0 -> noWhen()
            1 -> lateinitError(s)
            2 -> NullPointerException(s)
            3 -> IllegalArgumentException(s)
            else -> IllegalStateException(s)
        }

    fun mkClosure(m: Module, c: IntArray, pc: Int, o: Array<Any?>, p: LongArray): Any {
        val fn = m.fns[c[pc + 2]]
        val b = c[pc + 3]
        val n = c[pc + 4]
        val rk = c[pc + 7]
        // the register of a number may still have an object from before
        val first = fn.pk.size - n
        val co =
            if (n == 0) NoO else Array(n) { if (fn.pk[first + it] == OBJECT) o[b + it] else null }
        // the same the other way round, and two references compare both arrays
        val cp =
            if (n == 0) NoP else LongArray(n) { if (fn.pk[first + it] == OBJECT) 0L else p[b + it] }
        if (rk < 0) return mkClo(c[pc + 5], c[pc + 6] != 0, fn, co, cp, null)
        val k = m.strs[rk]
        val r = mkClo(c[pc + 5], c[pc + 6] != 0, fn, co, cp, k)
        return if (c[pc + 6] != 0 || k.startsWith("prop ")) r
        else
            mkRef(
                r,
                c[pc + 5],
                k.substringBefore('(').substringAfterLast('/').substringAfterLast('.'),
            )
    }

    private const val OBJECT: Byte = 0
    private val NoO = arrayOfNulls<Any?>(0)
    private val NoP = LongArray(0)

    private fun subS(f: Frame, fn: Fn, o: Array<Any?>, p: LongArray, b: Int): Int {
        val n = fn.pk.size
        val no = arrayOfNulls<Any?>(fn.nregs)
        val np = LongArray(fn.nregs)
        for (i in 0 until n) {
            no[i] = o[b + i]
            np[i] = p[b + i]
        }
        o.fill(null, b)
        val nf = Frame(fn, no, np)
        nf.comp = f.cont()
        val st = run(nf)
        if (st == 0) o[b] = nf.ro
        return st
    }

    private fun method(r: Any?, k: Int): Fn {
        if (r == null) throw NullPointerException()
        val x = h(r)
        return x.c.vt[k] ?: throw IllegalStateException("no method $k in ${x.c.name}")
    }

    // Rare instructions live outside of exec: its native stack frame has a slot for every object
    // any instruction handles, and the JVM does not compile methods over 8,000 bytes.
    private fun cat(c: IntArray, pc: Int, o: Array<Any?>) {
        val b = c[pc + 2]
        val n = c[pc + 3]
        val sb = StringBuilder()
        for (i in 0 until n) sb.append(o[b + i])
        o[c[pc + 1]] = sb.toString()
    }

    private fun kcls(c: IntArray, pc: Int, o: Array<Any?>) {
        val v = o[c[pc + 2]]!!
        o[c[pc + 1]] = if (v is IObj) v.overdubH().c.kls else v::class
    }

    private fun pref(m: Module, c: IntArray, pc: Int, o: Array<Any?>) {
        val b = c[pc + 3]
        o[c[pc + 1]] = mkProp(m.strs[c[pc + 2]], c[pc + 4], o[b], o[b + 1])
    }

    private fun clos(m: Module, c: IntArray, pc: Int, o: Array<Any?>, p: LongArray) {
        o[c[pc + 1]] = mkClosure(m, c, pc, o, p)
    }

    private fun narr(c: IntArray, pc: Int, o: Array<Any?>, p: LongArray) {
        o[c[pc + 1]] = newArr(c[pc + 3], p[c[pc + 2]].toInt())
    }

    private fun nref(c: IntArray, pc: Int, o: Array<Any?>) {
        o[c[pc + 1]] = Ref(null, 0L)
    }

    private fun nlr(c: IntArray, pc: Int, o: Array<Any?>) {
        val t = o[c[pc + 1]] as Ref
        if (c[pc] == Op.THN) throw NLR(t, c[pc + 2])
        if (t.p != 0L) throw NLR(t, (t.p - 1).toInt())
    }

    private fun jnlr(c: IntArray, pc: Int, o: Array<Any?>): Int {
        val e = o[c[pc + 1]]
        val mine = e is NLR && e.token === o[c[pc + 2]] && e.target == c[pc + 3]
        return if (mine) c[pc + 4] else pc + 5
    }

    private fun cell(c: IntArray, pc: Int, o: Array<Any?>, p: LongArray) {
        val x = c[pc + 1]
        when (c[pc]) {
            Op.CEL -> o[x] = Cell()
            Op.CGO -> o[x] = (o[c[pc + 2]] as Cell).o
            Op.CSO -> (o[x] as Cell).o = o[c[pc + 2]]
            Op.CGP -> p[x] = (o[c[pc + 2]] as Cell).p
            else -> (o[x] as Cell).p = p[c[pc + 2]]
        }
    }

    private fun ckc(m: Module, c: IntArray, pc: Int, o: Array<Any?>) {
        val v = o[c[pc + 1]]
        if (!(v is IObj && sub(v.overdubH(), m, c[pc + 2]))) cce(v, m.classes[c[pc + 2]].name)
    }

    private fun calF(g: Any?, n: Int, o: Array<Any?>, b: Int) {
        o[b] = callF(g, n, o, b)
    }

    /**
     * The four suspending calls; true = suspended. Then another thread may already continue this
     * frame, so nothing here touches it any more. The frame gives its arguments away before the
     * call: while it waits, it must not keep what only the called function needed.
     */
    private fun susp(
        f: Frame,
        m: Module,
        c: IntArray,
        pc: Int,
        o: Array<Any?>,
        p: LongArray,
    ): Boolean {
        val b = c[pc + 2]
        f.sreg = b
        val r =
            when (c[pc]) {
                Op.CALIS -> {
                    f.next = pc + 3
                    return subS(f, m.fns[c[pc + 1]], o, p, b) != 0
                }
                Op.CALVS -> {
                    f.next = pc + 4
                    return subS(f, h(o[b]).c.vt[c[pc + 1]]!!, o, p, b) != 0
                }
                Op.CALNS -> {
                    f.next = pc + 3
                    startN(m.host, c[pc + 1], o, p, b, f.cont())
                }
                else -> {
                    f.next = pc + 3
                    startF(c[pc + 1], o, b, f.cont())
                }
            }
        if (r === COROUTINE_SUSPENDED) return true
        o[b] = r
        return false
    }

    private fun startN(
        host: OverdubHost,
        id: Int,
        o: Array<Any?>,
        p: LongArray,
        b: Int,
        c: Continuation<Any?>,
    ): Any? {
        val a = taken(o, b)
        val s: suspend () -> Any? = { host.callS(id, a, p, b) }
        return started(s, a, c)
    }

    /** The registers from [b] on, moved out of [o] to the same places. */
    private fun taken(o: Array<Any?>, b: Int): Array<Any?> {
        val a = arrayOfNulls<Any?>(o.size)
        for (i in b until o.size) {
            a[i] = o[i]
            o[i] = null
        }
        return a
    }

    /** The call has read its arguments [a] before it suspends, but [s] would keep them. */
    private fun started(s: suspend () -> Any?, a: Array<Any?>, c: Continuation<Any?>): Any? {
        val r = s.startCoroutineUninterceptedOrReturn(c)
        if (r === COROUTINE_SUSPENDED) a.fill(null)
        return r
    }

    private fun startF(n: Int, o: Array<Any?>, b: Int, c: Continuation<Any?>): Any? {
        val fv = o[b]
        val a = taken(o, b)
        if (fv is Clo && fv.fn.suspend)
            return startS(fv.fn, Array(n) { a[b + 1 + it] }, fv.co, fv.cp, c)
        val s: suspend () -> Any? = { callFS(a[b], n, a, b) }
        return started(s, a, c)
    }

    /**
     * FnGen.forLoop ends an inclusive range with JEQ, LADD, JMP. Test before stepping, even at
     * Long.MAX_VALUE. On the way back, execute the usual MOVP at the head in the same dispatch.
     * These can also be unrelated instructions, so use each one's actual registers in order.
     */
    internal inline fun jumpIfEqual(c: IntArray, pc: Int, p: LongArray): Int {
        if (p[c[pc + 1]] == p[c[pc + 2]]) return c[pc + 3]
        val add = pc + 4
        if (add > c.size - 6 || c[add] != Op.LADD || c[add + 4] != Op.JMP) return add
        p[c[add + 1]] = p[c[add + 2]] + p[c[add + 3]]
        val head = c[add + 5]
        if (c[head] != Op.MOVP) return head
        p[c[head + 1]] = p[c[head + 2]]
        return head + 3
    }

    fun exec(root: Frame): Int {
        var f = root.cur!!
        frame@ while (true) { // once per call and return between interpreted functions
            val fn = f.fn
            val c = fn.code
            val o = f.o
            val p = f.p
            val m = fn.m
            val host = m.host
            var pc = f.pc
            while (true) when (c[pc]) {
                Op.NOP -> pc += 1
                Op.MOVO -> {
                    o[c[pc + 1]] = o[c[pc + 2]]
                    pc += 3
                }
                Op.MOVP -> {
                    p[c[pc + 1]] = p[c[pc + 2]]
                    pc += 3
                }
                Op.LDI -> {
                    p[c[pc + 1]] = c[pc + 2].toLong()
                    pc += 3
                }
                Op.LDF -> {
                    p[c[pc + 1]] = overdubFlags(m.longs[c[pc + 2]]).toLong()
                    pc += 3
                }
                Op.LDJ -> {
                    p[c[pc + 1]] = m.longs[c[pc + 2]]
                    pc += 3
                }
                Op.LDS -> {
                    o[c[pc + 1]] = m.strs[c[pc + 2]]
                    pc += 3
                }
                Op.NUL -> {
                    o[c[pc + 1]] = null
                    pc += 2
                }
                Op.CLR -> {
                    o.fill(null, c[pc + 1], c[pc + 1] + c[pc + 2])
                    pc += 3
                }
                Op.UNT -> {
                    o[c[pc + 1]] = Unit
                    pc += 2
                }
                Op.BOX -> {
                    o[c[pc + 1]] = box(c[pc + 3], p[c[pc + 2]])
                    pc += 4
                }
                Op.UNB -> {
                    f.pc = pc
                    p[c[pc + 1]] = unbox(c[pc + 3], o[c[pc + 2]])
                    pc += 4
                }
                Op.ADD -> {
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() + p[c[pc + 3]].toInt()).toLong()
                    pc += 4
                }
                Op.SUB -> {
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() - p[c[pc + 3]].toInt()).toLong()
                    pc += 4
                }
                Op.MUL -> {
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() * p[c[pc + 3]].toInt()).toLong()
                    pc += 4
                }
                Op.DIV -> {
                    f.pc = pc
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() / p[c[pc + 3]].toInt()).toLong()
                    pc += 4
                }
                Op.REM -> {
                    f.pc = pc
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() % p[c[pc + 3]].toInt()).toLong()
                    pc += 4
                }
                Op.AND,
                Op.LAND -> {
                    p[c[pc + 1]] = p[c[pc + 2]] and p[c[pc + 3]]
                    pc += 4
                }
                Op.OR,
                Op.LOR -> {
                    p[c[pc + 1]] = p[c[pc + 2]] or p[c[pc + 3]]
                    pc += 4
                }
                Op.XOR,
                Op.LXOR -> {
                    p[c[pc + 1]] = p[c[pc + 2]] xor p[c[pc + 3]]
                    pc += 4
                }
                Op.SHL -> {
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() shl p[c[pc + 3]].toInt()).toLong()
                    pc += 4
                }
                Op.SHR -> {
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() shr p[c[pc + 3]].toInt()).toLong()
                    pc += 4
                }
                Op.USHR -> {
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() ushr p[c[pc + 3]].toInt()).toLong()
                    pc += 4
                }
                Op.NEG -> {
                    p[c[pc + 1]] = (-p[c[pc + 2]].toInt()).toLong()
                    pc += 3
                }
                Op.INV,
                Op.LINV -> {
                    p[c[pc + 1]] = p[c[pc + 2]].inv()
                    pc += 3
                }
                Op.LADD -> {
                    p[c[pc + 1]] = p[c[pc + 2]] + p[c[pc + 3]]
                    pc += 4
                }
                Op.LSUB -> {
                    p[c[pc + 1]] = p[c[pc + 2]] - p[c[pc + 3]]
                    pc += 4
                }
                Op.LMUL -> {
                    p[c[pc + 1]] = p[c[pc + 2]] * p[c[pc + 3]]
                    pc += 4
                }
                Op.LDIV -> {
                    f.pc = pc
                    p[c[pc + 1]] = p[c[pc + 2]] / p[c[pc + 3]]
                    pc += 4
                }
                Op.LREM -> {
                    f.pc = pc
                    p[c[pc + 1]] = p[c[pc + 2]] % p[c[pc + 3]]
                    pc += 4
                }
                Op.LSHL -> {
                    p[c[pc + 1]] = p[c[pc + 2]] shl p[c[pc + 3]].toInt()
                    pc += 4
                }
                Op.LSHR -> {
                    p[c[pc + 1]] = p[c[pc + 2]] shr p[c[pc + 3]].toInt()
                    pc += 4
                }
                Op.LUSHR -> {
                    p[c[pc + 1]] = p[c[pc + 2]] ushr p[c[pc + 3]].toInt()
                    pc += 4
                }
                Op.LNEG -> {
                    p[c[pc + 1]] = -p[c[pc + 2]]
                    pc += 3
                }
                Op.FADD -> {
                    p[c[pc + 1]] = (fl(p[c[pc + 2]]) + fl(p[c[pc + 3]])).toRawBits().toLong()
                    pc += 4
                }
                Op.FSUB -> {
                    p[c[pc + 1]] = (fl(p[c[pc + 2]]) - fl(p[c[pc + 3]])).toRawBits().toLong()
                    pc += 4
                }
                Op.FMUL -> {
                    p[c[pc + 1]] = (fl(p[c[pc + 2]]) * fl(p[c[pc + 3]])).toRawBits().toLong()
                    pc += 4
                }
                Op.FDIV -> {
                    p[c[pc + 1]] = (fl(p[c[pc + 2]]) / fl(p[c[pc + 3]])).toRawBits().toLong()
                    pc += 4
                }
                Op.FREM -> {
                    p[c[pc + 1]] = (fl(p[c[pc + 2]]) % fl(p[c[pc + 3]])).toRawBits().toLong()
                    pc += 4
                }
                Op.FNEG -> {
                    p[c[pc + 1]] = (-fl(p[c[pc + 2]])).toRawBits().toLong()
                    pc += 3
                }
                Op.DADD -> {
                    p[c[pc + 1]] = (db(p[c[pc + 2]]) + db(p[c[pc + 3]])).toRawBits()
                    pc += 4
                }
                Op.DSUB -> {
                    p[c[pc + 1]] = (db(p[c[pc + 2]]) - db(p[c[pc + 3]])).toRawBits()
                    pc += 4
                }
                Op.DMUL -> {
                    p[c[pc + 1]] = (db(p[c[pc + 2]]) * db(p[c[pc + 3]])).toRawBits()
                    pc += 4
                }
                Op.DDIV -> {
                    p[c[pc + 1]] = (db(p[c[pc + 2]]) / db(p[c[pc + 3]])).toRawBits()
                    pc += 4
                }
                Op.DREM -> {
                    p[c[pc + 1]] = (db(p[c[pc + 2]]) % db(p[c[pc + 3]])).toRawBits()
                    pc += 4
                }
                Op.DNEG -> {
                    p[c[pc + 1]] = (-db(p[c[pc + 2]])).toRawBits()
                    pc += 3
                }
                Op.CONV -> {
                    p[c[pc + 1]] = conv(c[pc + 3], p[c[pc + 2]])
                    pc += 4
                }
                Op.ADDI -> {
                    p[c[pc + 1]] = (p[c[pc + 2]].toInt() + c[pc + 3]).toLong()
                    pc += 4
                }
                Op.LT -> {
                    p[c[pc + 1]] = bl(p[c[pc + 2]] < p[c[pc + 3]])
                    pc += 4
                }
                Op.LE -> {
                    p[c[pc + 1]] = bl(p[c[pc + 2]] <= p[c[pc + 3]])
                    pc += 4
                }
                Op.EQ -> {
                    p[c[pc + 1]] = bl(p[c[pc + 2]] == p[c[pc + 3]])
                    pc += 4
                }
                Op.NE -> {
                    p[c[pc + 1]] = bl(p[c[pc + 2]] != p[c[pc + 3]])
                    pc += 4
                }
                Op.FLT -> {
                    p[c[pc + 1]] = bl(fl(p[c[pc + 2]]) < fl(p[c[pc + 3]]))
                    pc += 4
                }
                Op.FLE -> {
                    p[c[pc + 1]] = bl(fl(p[c[pc + 2]]) <= fl(p[c[pc + 3]]))
                    pc += 4
                }
                Op.FEQ -> {
                    p[c[pc + 1]] = bl(fl(p[c[pc + 2]]) == fl(p[c[pc + 3]]))
                    pc += 4
                }
                Op.DLT -> {
                    p[c[pc + 1]] = bl(db(p[c[pc + 2]]) < db(p[c[pc + 3]]))
                    pc += 4
                }
                Op.DLE -> {
                    p[c[pc + 1]] = bl(db(p[c[pc + 2]]) <= db(p[c[pc + 3]]))
                    pc += 4
                }
                Op.DEQ -> {
                    p[c[pc + 1]] = bl(db(p[c[pc + 2]]) == db(p[c[pc + 3]]))
                    pc += 4
                }
                Op.CMPJ -> {
                    p[c[pc + 1]] = p[c[pc + 2]].compareTo(p[c[pc + 3]]).toLong()
                    pc += 4
                }
                Op.CMPF -> {
                    p[c[pc + 1]] = fl(p[c[pc + 2]]).compareTo(fl(p[c[pc + 3]])).toLong()
                    pc += 4
                }
                Op.CMPD -> {
                    p[c[pc + 1]] = db(p[c[pc + 2]]).compareTo(db(p[c[pc + 3]])).toLong()
                    pc += 4
                }
                Op.NOT -> {
                    p[c[pc + 1]] = p[c[pc + 2]] xor 1L
                    pc += 3
                }
                Op.EQO -> {
                    f.pc = pc
                    p[c[pc + 1]] = bl(o[c[pc + 2]] == o[c[pc + 3]])
                    pc += 4
                }
                Op.EQR -> {
                    p[c[pc + 1]] = bl(o[c[pc + 2]] === o[c[pc + 3]])
                    pc += 4
                }
                Op.JMP -> pc = c[pc + 1]
                Op.JZ -> pc = if (p[c[pc + 1]] == 0L) c[pc + 2] else pc + 3
                Op.JNZ -> pc = if (p[c[pc + 1]] != 0L) c[pc + 2] else pc + 3
                Op.JLT -> pc = if (p[c[pc + 1]] < p[c[pc + 2]]) c[pc + 3] else pc + 4
                Op.JLE -> pc = if (p[c[pc + 1]] <= p[c[pc + 2]]) c[pc + 3] else pc + 4
                Op.JEQ -> pc = jumpIfEqual(c, pc, p)
                Op.JNE -> pc = if (p[c[pc + 1]] != p[c[pc + 2]]) c[pc + 3] else pc + 4
                Op.JNUL -> pc = if (o[c[pc + 1]] == null) c[pc + 2] else pc + 3
                Op.JNN -> pc = if (o[c[pc + 1]] != null) c[pc + 2] else pc + 3
                Op.JEQI -> pc = if (p[c[pc + 1]] == c[pc + 2].toLong()) c[pc + 3] else pc + 4
                Op.JNEI -> pc = if (p[c[pc + 1]] != c[pc + 2].toLong()) c[pc + 3] else pc + 4
                Op.JLTI -> pc = if (p[c[pc + 1]] < c[pc + 2].toLong()) c[pc + 3] else pc + 4
                Op.JGEI -> pc = if (p[c[pc + 1]] >= c[pc + 2].toLong()) c[pc + 3] else pc + 4
                Op.NREF -> {
                    nref(c, pc, o)
                    pc += 2
                }
                Op.RGO -> {
                    o[c[pc + 1]] = (o[c[pc + 2]] as Ref).o
                    pc += 3
                }
                Op.RSO -> {
                    (o[c[pc + 1]] as Ref).o = o[c[pc + 2]]
                    pc += 3
                }
                Op.RGP -> {
                    p[c[pc + 1]] = (o[c[pc + 2]] as Ref).p
                    pc += 3
                }
                Op.RSP -> {
                    (o[c[pc + 1]] as Ref).p = p[c[pc + 2]]
                    pc += 3
                }
                Op.CALN -> {
                    f.pc = pc
                    host.call(c[pc + 1], o, p, c[pc + 2])
                    pc += 3
                }
                Op.CALI -> {
                    f.pc = pc
                    f = push(root, f, m.fns[c[pc + 1]], c[pc + 2])
                    continue@frame
                }
                Op.CALNS,
                Op.CALIS,
                Op.CALFS -> {
                    f.pc = pc
                    if (susp(f, m, c, pc, o, p)) return 1
                    pc += 3
                }
                Op.CALVS -> {
                    f.pc = pc
                    if (susp(f, m, c, pc, o, p)) return 1
                    pc += 4
                }
                Op.CALV -> {
                    f.pc = pc
                    f = push(root, f, method(o[c[pc + 2]], c[pc + 1]), c[pc + 2])
                    continue@frame
                }
                Op.CALF -> {
                    f.pc = pc
                    val b = c[pc + 2]
                    val g = o[b]
                    if (g is Clo && !g.fn.suspend) {
                        f = pushClo(root, f, g, c[pc + 1], b)
                        continue@frame
                    }
                    calF(g, c[pc + 1], o, b)
                    pc += 3
                }
                Op.CLO -> {
                    clos(m, c, pc, o, p)
                    pc += 8
                }
                Op.NEW -> {
                    o[c[pc + 1]] = alloc(m, c[pc + 2])
                    pc += 3
                }
                Op.GFO -> {
                    f.pc = pc
                    o[c[pc + 1]] = h(o[c[pc + 2]]).f[c[pc + 3]]
                    pc += 4
                }
                Op.GFP -> {
                    f.pc = pc
                    p[c[pc + 1]] = h(o[c[pc + 2]]).q[c[pc + 3]]
                    pc += 4
                }
                Op.SFO -> {
                    f.pc = pc
                    h(o[c[pc + 1]]).f[c[pc + 2]] = o[c[pc + 3]]
                    pc += 4
                }
                Op.SFP -> {
                    f.pc = pc
                    h(o[c[pc + 1]]).q[c[pc + 2]] = p[c[pc + 3]]
                    pc += 4
                }
                Op.GST -> {
                    f.pc = pc
                    val s = m.statics[c[pc + 2]]
                    o[c[pc + 1]] = if (s.isReady) s.v else s.get()
                    pc += 3
                }
                Op.SST -> {
                    m.statics[c[pc + 1]].set(o[c[pc + 2]])
                    pc += 3
                }
                Op.ISC -> {
                    val v = o[c[pc + 2]]
                    p[c[pc + 1]] = bl(v is IObj && sub(v.overdubH(), m, c[pc + 3]))
                    pc += 4
                }
                Op.CKC -> {
                    f.pc = pc
                    ckc(m, c, pc, o)
                    pc += 3
                }
                Op.CCE -> {
                    f.pc = pc
                    cce(o[c[pc + 1]], m.strs[c[pc + 2]])
                }
                Op.ALN -> {
                    f.pc = pc
                    p[c[pc + 1]] = alen(o[c[pc + 2]]).toLong()
                    pc += 3
                }
                Op.AGO -> {
                    f.pc = pc
                    o[c[pc + 1]] = (o[c[pc + 2]] as Array<Any?>)[p[c[pc + 3]].toInt()]
                    pc += 4
                }
                Op.AGI -> {
                    f.pc = pc
                    p[c[pc + 1]] = (o[c[pc + 2]] as IntArray)[p[c[pc + 3]].toInt()].toLong()
                    pc += 4
                }
                Op.AGT -> {
                    f.pc = pc
                    p[c[pc + 1]] = aget(c[pc + 4], o[c[pc + 2]], p[c[pc + 3]].toInt())
                    pc += 5
                }
                Op.ASO -> {
                    f.pc = pc
                    val arr = o[c[pc + 1]] as Array<Any?>
                    arr[p[c[pc + 2]].toInt()] = o[c[pc + 3]]
                    pc += 4
                }
                Op.ASI -> {
                    f.pc = pc
                    (o[c[pc + 1]] as IntArray)[p[c[pc + 2]].toInt()] = p[c[pc + 3]].toInt()
                    pc += 4
                }
                Op.AST -> {
                    f.pc = pc
                    aset(c[pc + 4], o[c[pc + 1]], p[c[pc + 2]].toInt(), p[c[pc + 3]])
                    pc += 5
                }
                Op.NAR -> {
                    f.pc = pc
                    narr(c, pc, o, p)
                    pc += 4
                }
                Op.SLEN -> {
                    f.pc = pc
                    p[c[pc + 1]] = (o[c[pc + 2]] as String).length.toLong()
                    pc += 3
                }
                Op.SCH -> {
                    f.pc = pc
                    p[c[pc + 1]] = (o[c[pc + 2]] as String)[p[c[pc + 3]].toInt()].code.toLong()
                    pc += 4
                }
                Op.CAT -> {
                    f.pc = pc
                    cat(c, pc, o)
                    pc += 4
                }
                Op.THR -> {
                    f.pc = pc
                    throw o[c[pc + 1]] as Throwable
                }
                Op.NPE -> {
                    f.pc = pc
                    if (o[c[pc + 1]] == null) throw NullPointerException()
                    pc += 2
                }
                Op.RTO -> {
                    f.ro = o[c[pc + 1]]
                    if (f === root) return 0
                    f = pop(root, f)
                    continue@frame
                }
                Op.RTP -> {
                    f.rp = p[c[pc + 1]]
                    if (f === root) return 0
                    f = pop(root, f)
                    continue@frame
                }
                Op.RTU -> {
                    f.ro = Unit
                    if (f === root) return 0
                    f = pop(root, f)
                    continue@frame
                }
                Op.GRD -> {
                    val e = o[c[pc + 1]]
                    if (e is NLR) {
                        f.pc = pc
                        throw e
                    }
                    pc += 2
                }
                Op.THN -> {
                    f.pc = pc
                    nlr(c, pc, o)
                }
                Op.CHN -> {
                    f.pc = pc
                    nlr(c, pc, o)
                    pc += 2
                }
                Op.JNLR -> pc = jnlr(c, pc, o)
                Op.ERR -> {
                    f.pc = pc
                    err(c[pc + 1], if (c[pc + 2] < 0) null else m.strs[c[pc + 2]])
                }
                Op.KCLS -> {
                    f.pc = pc
                    kcls(c, pc, o)
                    pc += 3
                }
                Op.KCC -> {
                    o[c[pc + 1]] = m.classes[c[pc + 2]].kls
                    pc += 3
                }
                Op.PREF -> {
                    pref(m, c, pc, o)
                    pc += 5
                }
                Op.CEL,
                Op.CGO,
                Op.CSO,
                Op.CGP,
                Op.CSP -> {
                    f.pc = pc
                    cell(c, pc, o, p)
                    pc += if (c[pc] == Op.CEL) 2 else 3
                }
                else -> bad(fn, c[pc], pc)
            }
        }
    }

    private fun bad(fn: Fn, op: Int, pc: Int): Nothing =
        throw IllegalStateException("bad opcode $op at $pc in ${fn.name}")

    private inline fun fl(v: Long) = Float.fromBits(v.toInt())

    private inline fun db(v: Long) = Double.fromBits(v)

    private inline fun bl(b: Boolean) = if (b) 1L else 0L
}

// These two exception classes are internal on Kotlin/Native, so they are produced by the language
// construct itself.
private fun noWhen(): Throwable = IllegalStateException("no when branch matched")

/**
 * KProperty for delegates and property references; arity = number of receivers the reference still
 * needs.
 */
/** Makes a callable reference (`::f`) out of its closure. */
internal expect fun mkRef(c: Any, arity: Int, name: String): Any

internal expect fun lateinitError(s: String?): Throwable

internal expect fun badEnum(cls: String, n: String): Throwable

/** Less native stack left than code needs to run safely. The JVM checks this itself. */
internal expect fun stackLow(): Boolean

/** An Error the app can catch, as on the JVM. */
internal expect fun stackOverflow(): Throwable

/** Runs [block] like `synchronized` of the JVM; Kotlin/Native has no monitors. */
internal expect fun monitor(on: Any, block: () -> Int): Int

internal expect fun newLock(): Any

internal expect fun lockOn(l: Any)

internal expect fun lockOff(l: Any)

/** `x::class` of an object whose class exists only in the patch. */
internal expect fun mkClass(c: ICls): Any

internal expect fun mkProp(name: String, arity: Int, get: Any?, set: Any?): Any

/** Runs a compiled primitive function when the platform supports it. */
internal expect fun runCompiled(frame: Frame): Boolean
