package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.op.Op
import java.util.BitSet

/**
 * What an instruction does with the registers for objects.
 *
 * @param size the number of words
 * @param sets the register that it writes, or -1
 * @param clean what it writes there is not worth clearing: null, a constant or a boxed number
 * @param next whether the instruction behind it can run after it
 */
private class Step(
    val size: Int,
    val uses: IntArray = NONE,
    val sets: Int = -1,
    val clean: Boolean = false,
    val target: Int = -1,
    val next: Boolean = true,
) {
    fun without() = Step(size, NONE, sets, clean, target, next)
}

private val NONE = IntArray(0)

/**
 * The registers with the objects that a call or a new lambda gets, by position. For entry points of
 * the app only the register behind the last one is known: what they do not read is left over from
 * an earlier expression.
 */
internal class Arguments {
    val exact = HashMap<Int, IntArray>()
    val atMost = HashMap<Int, Int>()
}

/** Calls that can keep the frame for as long as the app runs. */
private val SUSPENDS = setOf(Op.CALNS, Op.CALIS, Op.CALVS, Op.CALFS)

/**
 * Drops references that the function does not need any more. Native code does the same: a suspended
 * function keeps only what it still uses, and a loop can run forever. The registers of the
 * interpreter would keep a large object until the function returns.
 *
 * [Op.CLR] goes in front of calls that suspend, and in front of a loop. All other calls stay as
 * they are, because looking after their registers would cost more than it saves.
 */
internal fun FnGen.dropDeadReferences(jumps: Collection<Int>, ends: Arguments) {
    val steps = LinkedHashMap<Int, Step>()
    var pc = 0
    while (pc < f.n) steps[pc] = step(pc, ends).also { pc += it.size }
    check(pc == f.n) { "an instruction of ${f.name} has another size" }
    val heads = steps.entries.mapNotNullTo(HashSet()) { (at, s) -> s.target.takeIf { it in 0..at } }
    if (heads.isEmpty() && steps.keys.none { f.code[it] in SUSPENDS }) return

    checkArguments(steps, ends)
    val live = liveness(steps)
    val dead = dead(steps, live) { it in heads || f.code[it] in SUSPENDS }
    val more = java.util.TreeMap<Int, IntArray>()
    for ((at, registers) in dead) {
        val words = clear(registers, live.getValue(at))
        if (words.isNotEmpty()) more[at] = words
    }
    if (more.isNotEmpty()) insert(more, jumps, heads)
}

/**
 * The runtime takes everything from the first argument on out of the frame before it calls a
 * function that suspends. Registers are used like a stack, so nobody may need them afterwards.
 */
private fun FnGen.checkArguments(steps: Map<Int, Step>, ends: Arguments) {
    // a virtual call does not say which of its arguments are numbers
    fun isVague(at: Int) = at in ends.atMost || f.code[at] == Op.CALV || f.code[at] == Op.CALVS
    val read = liveness(steps.mapValues { (at, s) -> if (isVague(at)) s.without() else s })
    for ((at, s) in steps) if (f.code[at] in SUSPENDS) {
        val then = read[at + s.size]?.nextSetBit(s.sets + 1) ?: -1
        val caught = f.handlers.filter { at >= it[0] && at < it[1] }
        if (
            then >= 0 ||
                caught.any { h ->
                    read.getValue(h[2]).nextSetBit(s.sets).let { it >= 0 && it != h[3] }
                }
        )
            no("internal error: ${f.name} uses an argument after the call")
    }
}

/** Ranges as long as possible: whatever nobody reads can be cleared along the way. */
private fun clear(registers: BitSet, live: BitSet): IntArray {
    val words = ArrayList<Int>()
    var from = registers.nextSetBit(0)
    while (from >= 0) {
        var end = from + 1
        while (true) {
            val next = registers.nextSetBit(end)
            if (next < 0 || live.nextSetBit(end) in end until next) break
            end = next + 1
        }
        words += listOf(Op.CLR, from, end - from)
        from = registers.nextSetBit(end)
    }
    return words.toIntArray()
}

/** The registers that somebody may still read, in front of every instruction. */
private fun FnGen.liveness(steps: Map<Int, Step>): Map<Int, BitSet> {
    val live = steps.keys.associateWith { BitSet() }
    val backwards = steps.entries.reversed()
    var changed = true
    while (changed) {
        changed = false
        for ((at, s) in backwards) {
            val now = BitSet()
            if (s.next) live[at + s.size]?.let(now::or)
            if (s.target >= 0) live[s.target]?.let(now::or)
            if (s.sets >= 0) now.clear(s.sets)
            for (r in s.uses) now.set(r)
            for (h in f.handlers) if (at >= h[0] && at < h[1]) {
                val caught = live.getValue(h[2]).clone() as BitSet
                caught.clear(h[3])
                now.or(caught)
            }
            if (now != live[at]) {
                live.getValue(at).or(now)
                changed = true
            }
        }
    }
    return live
}

/** For each place that [clears], the registers that have an object which nobody reads again. */
private fun FnGen.dead(
    steps: Map<Int, Step>,
    live: Map<Int, BitSet>,
    clears: (Int) -> Boolean,
): Map<Int, BitSet> {
    val full = HashMap<Int, BitSet>()
    val open = ArrayDeque<Int>()
    fun reach(at: Int, state: BitSet) {
        val known = full[at]
        if (known == null) full[at] = state.clone() as BitSet
        else {
            val before = known.cardinality()
            known.or(state)
            if (known.cardinality() == before) return
        }
        open.add(at)
    }
    reach(0, BitSet().also { for ((i, k) in f.pk.withIndex()) if (k == 0) it.set(i) })
    while (open.isNotEmpty()) {
        val at = open.removeFirst()
        val s = steps[at] ?: continue
        val state = full.getValue(at).clone() as BitSet
        // a loop only clears them once, so the next round can have others
        if (f.code[at] in SUSPENDS) state.and(live.getValue(at))
        // it can fail before and after it has written its result
        for (h in f.handlers) if (at >= h[0] && at < h[1]) {
            val caught = state.clone() as BitSet
            if (s.sets >= 0) caught.set(s.sets)
            caught.set(h[3])
            reach(h[2], caught)
        }
        if (f.code[at] in SUSPENDS) state.clear(s.sets + 1, f.nregs + 1)
        if (s.sets >= 0) state.set(s.sets, !s.clean)
        if (s.next) reach(at + s.size, state)
        if (s.target >= 0) reach(s.target, state)
    }
    return full.filterKeys(clears).mapValues { (at, state) ->
        (state.clone() as BitSet).also { it.andNot(live.getValue(at)) }
    }
}

/**
 * Puts the words in [more] in front of the instructions at these places. A jump back to one of the
 * [heads] goes behind them, as the next round has nothing new to clear.
 */
private fun FnGen.insert(more: Map<Int, IntArray>, jumps: Collection<Int>, heads: Set<Int>) {
    val old = f.code
    val size = f.n
    val before = IntArray(size + 1)
    val behind = IntArray(size + 1)
    val code = IntArray(size + more.values.sumOf { it.size })
    var n = 0
    for (at in 0..size) {
        before[at] = n
        more[at]?.let {
            it.copyInto(code, n)
            n += it.size
        }
        behind[at] = n
        if (at < size) code[n++] = old[at]
    }
    for (at in jumps) {
        val to = old[at]
        val again = to <= at && to in heads && old[to] !in SUSPENDS
        code[behind[at]] = if (again) behind[to] else before[to]
    }
    f.code = code
    f.n = n
    val fixes =
        f.fixes.map {
            Fix(behind[it.pos], it.kind, it.v, if (it.opPos < 0) -1 else behind[it.opPos]).apply {
                owner = it.owner
                means = it.means
            }
        }
    f.fixes.clear()
    f.fixes += fixes
    val same = f.same.entries.associate { (at, x) -> behind[at] to (before[x.first] to x.second) }
    f.same.clear()
    f.same += same
    for (h in f.handlers) for (i in 0..2) h[i] = before[h[i]]
    for (line in f.lines) line[0] = before[line[0]]
    for (places in listOf(f.groupKeys, f.callFlags)) {
        val moved = places.mapKeys { behind[it.key] }
        places.clear()
        places += moved
    }
}

private fun FnGen.step(pc: Int, ends: Arguments): Step {
    val c = f.code
    fun word(i: Int) = c[pc + i]
    f.same[pc]?.let { (end, _) ->
        return Step(end - pc, sets = word(1))
    }
    fun range(from: Int, count: Int) = IntArray(count) { from + it }
    fun call(size: Int, b: Int, end: Int) =
        Step(size, range(b, (end - b).coerceAtLeast(0)), sets = b)
    fun direct(b: Int) =
        ends.exact[pc]?.let { Step(3, it, sets = b) } ?: call(3, b, ends.atMost[pc] ?: f.nregs)
    return when (val op = c[pc]) {
        Op.NOP -> Step(1)
        Op.MOVO,
        Op.RGO,
        Op.KCLS -> Step(3, intArrayOf(word(2)), sets = word(1))
        Op.MOVP,
        Op.LDI,
        Op.LDJ,
        Op.LDF,
        Op.NEG,
        Op.INV,
        Op.LNEG,
        Op.LINV,
        Op.FNEG,
        Op.DNEG,
        Op.NOT -> Step(3)
        Op.LDS,
        Op.KCC -> Step(3, sets = word(1), clean = true)
        Op.NUL,
        Op.UNT -> Step(2, sets = word(1), clean = true)
        Op.BOX -> Step(4, sets = word(1), clean = true)
        Op.UNB,
        Op.GFP,
        Op.ISC,
        Op.AGI,
        Op.SCH -> Step(4, intArrayOf(word(2)))
        in Op.ADD..Op.REM,
        in Op.AND..Op.USHR,
        in Op.LADD..Op.LUSHR,
        in Op.FADD..Op.FREM,
        in Op.DADD..Op.DREM,
        in Op.CONV..Op.CMPD -> Step(4)
        Op.EQO,
        Op.EQR -> Step(4, intArrayOf(word(2), word(3)))
        Op.JMP -> Step(2, target = word(1), next = false)
        Op.JZ,
        Op.JNZ -> Step(3, target = word(2))
        Op.JNUL,
        Op.JNN -> Step(3, intArrayOf(word(1)), target = word(2))
        Op.JLT,
        Op.JLE,
        Op.JEQ,
        Op.JNE,
        in Op.JEQI..Op.JGEI -> Step(4, target = word(3))
        Op.NREF -> Step(2, sets = word(1))
        Op.RSO -> Step(3, intArrayOf(word(1), word(2)))
        Op.RGP,
        Op.ALN,
        Op.SLEN,
        Op.SST -> Step(3, intArrayOf(word(2)))
        Op.RSP,
        Op.CKC -> Step(3, intArrayOf(word(1)))
        Op.CALN,
        Op.CALI,
        Op.CALNS,
        Op.CALIS -> direct(word(2))
        Op.CALV,
        Op.CALVS -> call(4, word(2), word(2) + word(3))
        Op.CALF,
        Op.CALFS -> call(3, word(2), word(2) + 1 + word(1))
        Op.CLO -> Step(8, ends.exact.getValue(pc), sets = word(1))
        Op.NEW,
        Op.GST -> Step(3, sets = word(1))
        Op.GFO,
        Op.AGO -> Step(4, intArrayOf(word(2)), sets = word(1))
        Op.SFO,
        Op.ASO -> Step(4, intArrayOf(word(1), word(3)))
        Op.SFP,
        Op.ASI -> Step(4, intArrayOf(word(1)))
        Op.AGT -> Step(5, intArrayOf(word(2)))
        Op.AST -> Step(5, intArrayOf(word(1)))
        Op.NAR -> Step(4, sets = word(1))
        Op.CAT -> Step(4, range(word(2), word(3)), sets = word(1))
        Op.THR,
        Op.RTO -> Step(2, intArrayOf(word(1)), next = false)
        Op.RTP -> Step(2, next = false)
        Op.RTU -> Step(1, next = false)
        Op.NPE,
        Op.GRD,
        Op.CHN -> Step(2, intArrayOf(word(1)))
        Op.CCE,
        Op.THN -> Step(3, intArrayOf(word(1)), next = false)
        Op.ERR -> Step(3, next = false)
        Op.JNLR -> Step(5, intArrayOf(word(1), word(2)), target = word(4))
        Op.PREF -> Step(5, range(word(3), 2), sets = word(1))
        Op.CLR -> Step(3)
        Op.CEL -> Step(2, sets = word(1))
        Op.CGO -> Step(3, intArrayOf(word(2)), sets = word(1))
        Op.CSO -> Step(3, intArrayOf(word(1), word(2)))
        Op.CGP -> Step(3, intArrayOf(word(2)))
        Op.CSP -> Step(3, intArrayOf(word(1)))
        else -> error("opcode $op is not known here")
    }
}
