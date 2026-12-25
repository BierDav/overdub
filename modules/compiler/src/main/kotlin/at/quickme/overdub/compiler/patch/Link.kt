@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Unsupported
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.op.Op
import java.io.*
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.util.*

class Link(
    val g: Gen,
    val nativeId: (String) -> Int?,
    val bmId: Map<String, Int>,
    val patched: (IrFunction) -> Boolean,
) {
    val fns = ArrayList<GFn>()
    val classes = ArrayList<GCls>()
    val statics = ArrayList<GStatic>()
    val strs = LinkedHashMap<String, Int>()
    val longs = LinkedHashMap<Long, Int>()
    val keys = LinkedHashMap<String, Int>()
    val errors = LinkedHashSet<String>()
    var where: (GFn) -> String = { "" }
    private var cur = ""

    private fun s(x: String) = strs.getOrPut(x) { strs.size }

    private fun direct(f: IrFunction): Boolean =
        f.isInline && f.body != null ||
            !isNativeKnown(f) ||
            (patched(f) && !overridable(f) && !throughApp)

    /**
     * Hot reload: calls of functions that the app has go through the app, so that code of an old
     * update, such as a click handler, finds the version of the newest one.
     */
    var throughApp = false

    /** Hot reload: what Compose has to run again. */
    internal var groups: List<DirtyGroup> = emptyList()

    private fun overridable(f: IrFunction) =
        f is IrSimpleFunction &&
            f.parentClassOrNull != null &&
            f.visibility != DescriptorVisibilities.PRIVATE &&
            !(f.modality == Modality.FINAL && f.overriddenSymbols.isEmpty()) &&
            !(f.parentAsClass.kind == ClassKind.OBJECT)

    var known: (IrFunction) -> Boolean = { true }

    private fun isNativeKnown(f: IrFunction) = known(f)

    fun fn(f: GFn): Int {
        if (f.id >= 0) return f.id
        f.id = fns.size
        fns.add(f)
        if (f.bad != null) {
            errors.add("$cur${f.name}: ${f.bad}")
            return f.id
        }
        if (f.n == 0) {
            errors.add("$cur${f.name}: not compiled")
            return f.id
        }
        for ((pos, key) in f.groupKeys) f.code[pos] = key
        for ((pos, call) in f.callFlags) {
            val both = call.toLong() shl 32 or (f.code[pos].toLong() and 0xffffffffL)
            f.code[pos - 2] = Op.LDF
            f.code[pos] = longs.getOrPut(both) { longs.size }
        }
        for (x in f.fixes) f.code[x.pos] =
            when (x.kind) {
                'N' ->
                    nativeId(x.v as String)
                        ?: run {
                            errors.add("$cur${f.name}: native API not in this app build: ${x.v}")
                            0
                        }
                'F' -> {
                    val t = x.v as IrFunction
                    if (direct(t)) {
                        f.code[x.opPos] = if (f.code[x.opPos] == Op.CALNS) Op.CALIS else Op.CALI
                        val gf =
                            try {
                                g.function(t).also { g.drain() }
                            } catch (e: Unsupported) {
                                errors.add("$cur${f.name} -> ${t.name}: ${e.message}")
                                null
                            }
                        if (gf == null) 0 else fn(gf)
                    } else
                        nativeId("call:" + Keys.fn(t))
                            ?: run {
                                errors.add("$cur${f.name}: no thunk for ${Keys.fn(t)}")
                                0
                            }
                }
                'I' -> fn(x.v as GFn)
                'S' -> s(x.v as String)
                'L' -> longs.getOrPut(x.v as Long) { longs.size }
                'C' -> cls(x.v as GCls)
                'V' -> st(x.v as GStatic)
                'K' -> keys.getOrPut(x.v as String) { keys.size }
                else -> error("fix")
            }
        return f.id
    }

    fun cls(c: GCls): Int {
        if (c.id >= 0) return c.id
        c.sup?.let { cls(it) }
        for (i in c.ifaces) cls(i)
        if (c.id >= 0) return c.id
        c.id = classes.size
        classes.add(c)
        for ((k, m) in c.methods) {
            keys.getOrPut(k) { keys.size }
            fn(m)
        }
        for (m in c.bridge.values) fn(m)
        return c.id
    }

    fun st(s: GStatic): Int {
        if (s.id >= 0) return s.id
        s.id = statics.size
        statics.add(s)
        fn(s.init!!)
        return s.id
    }

    fun write(hostId: String, label: String, entries: List<Pair<Int, GFn>>): ByteArray {
        for (e in entries) {
            cur = where(e.second)
            fn(e.second)
        }
        val k =
            listOf("equals(kotlin.Any?)", "hashCode()", "toString()", "compareTo").map {
                keys.getOrPut(it) { keys.size }
            }
        val o = ByteArrayOutputStream()
        fun v(x: Int) {
            var z = (x shl 1) xor (x shr 31)
            while (z ushr 7 != 0) {
                o.write(z and 127 or 128)
                z = z ushr 7
            }
            o.write(z)
        }
        fun u(x: Int) {
            var z = x
            while (z ushr 7 != 0) {
                o.write(z and 127 or 128)
                z = z ushr 7
            }
            o.write(z)
        }
        fun str(x: String) {
            u(x.length)
            for (c in x) u(c.code)
        }
        o.write("OVD1".toByteArray())
        v(Op.FORMAT)
        str(hostId)
        str(label)
        val ns = fns.map { s(if (debugNames) it.name else "") }
        val cn = classes.map { s(it.name) }
        v(strs.size)
        for (x in strs.keys) str(x)
        v(longs.size)
        for (x in longs.keys) for (i in 0 until 8) o.write((x ushr (8 * i)).toInt())
        v(classes.size)
        for ((i, c) in classes.withIndex()) {
            v(cn[i])
            v(c.sup?.id ?: -1)
            v(c.ifaces.size)
            for (x in c.ifaces) v(x.id)
            v(c.nf)
            v(c.flags)
            v(c.methods.size)
            for ((kk, m) in c.methods) {
                v(keys[kk]!!)
                v(m.id)
            }
            val br = c.bridge.entries.mapNotNull { (kk, m) -> bmId[kk]?.let { it to m.id } }.toMap()
            // an override that native code cannot reach would silently not be called
            for ((m, kk) in c.bridge.entries.groupBy({ it.value }, { it.key })) if (
                kk.none { k -> k in bmId || ANY_MEMBERS.any { k.endsWith(".$it") } } &&
                    m !in c.methods.filterKeys { it == "compareTo" }.values
            )
                errors.add(
                    "${c.name} overrides ${m.name}, but the installed app cannot call the new version"
                )
            v(br.size)
            for ((a, b) in br) {
                v(a)
                v(b)
            }
        }
        v(fns.size)
        for ((i, f) in fns.withIndex()) {
            v(ns[i])
            v(f.pk.size)
            for (x in f.pk) v(x)
            v(f.ret)
            v(f.nregs.coerceAtLeast(f.pk.size))
            v((if (f.suspend) 1 else 0) + (if (f.sync) 2 else 0))
            v(f.code.size)
            for (x in f.code) v(x)
            v(f.handlers.size)
            for (h in f.handlers) for (x in h) v(x)
        }
        v(keys.size)
        v(statics.size)
        for (x in statics) v(x.init!!.id)
        v(entries.size)
        for ((a, b) in entries) {
            v(a)
            v(b.id)
        }
        for (x in k) v(x)
        v(reinit.size)
        for ((a, b, c) in reinit) {
            v(a)
            v(b)
            v(c)
        }
        v(
            (if (replaces) 1 else 0) or
                (if (
                    classes.any { c -> c.ir?.let(::hasState) == true } ||
                        statics.any { !it.key.startsWith("touch:") && it.key !in stateless }
                )
                    2
                else 0)
        )
        v(texts.size)
        for (t in texts) {
            str(t.path)
            for (x in listOf(t.offset, t.size)) for (i in 0 until 8) o.write(
                (x ushr (8 * i)).toInt()
            )
            v(t.record.size)
            o.write(t.record)
        }
        v(groups.size)
        for (x in groups) {
            v(x.key)
            v(x.entry)
            for (h in listOf(x.code, x.shape, x.installedShape ?: "0")) {
                val bits = h.toULong(16).toLong()
                for (i in 0 until 8) o.write((bits ushr (8 * i)).toInt())
            }
            for (calls in listOf(x.calls, x.installedCalls)) {
                v(calls.size)
                for ((name, arguments) in calls) {
                    v(name)
                    v(arguments)
                }
            }
        }
        v(files.size)
        for (x in files) {
            str(x.path)
            str(x.name)
            v(if (x.needsDisk) 1 else 0)
            v(x.content.size)
            o.write(x.content)
        }
        return o.toByteArray()
    }

    /** Static values and objects that a running app can lose: they always come out the same. */
    var stateless: Set<String> = emptySet()

    private fun hasState(c: IrClass) = !c.isInsideCode() && "obj:" + Keys.cls(c) !in stateless

    var texts: Collection<PatchText> = emptyList()
    internal var files: Collection<PatchFile> = emptyList()

    var debugNames = true
    /**
     * Changed initializers of static `val`s: function id in the app, field setter, field getter;
     * run once when a patch is applied to the running app.
     */
    val reinit = ArrayList<Triple<Int, Int, Int>>()
    /**
     * The patch replaces classes of the app; objects of the old ones may be alive, so it cannot
     * take over in a running app.
     */
    var replaces = false

    fun dump(): String =
        fns.joinToString("\n") { f ->
            "fn ${f.id} ${f.name} regs=${f.nregs} pk=${f.pk} ret=${f.ret}\n  " +
                f.code.joinToString(" ")
        }
}

/**
 * Content hash of a function, stable across builds: symbols by key, nested functions and local
 * classes by content.
 */
/** Every object of a patch class forwards these itself. */
private val ANY_MEMBERS =
    listOf(
        "equals(kotlin.Any?):kotlin.Boolean",
        "hashCode():kotlin.Int",
        "toString():kotlin.String",
    )

class Hash(val g: Gen, val constKey: (IrFunction) -> String) {
    val text = java.util.TreeMap<String, String>()
    private val memo = HashMap<Any, String>()
    private val open = HashSet<Any>()

    fun of(f: GFn): String {
        memo[f]?.let {
            return it
        }
        if (!open.add(f)) return "rec:" + f.name
        val sb = StringBuilder()
        sb.append(f.pk).append(f.ret).append(f.suspend)
        if (f.sync) sb.append("sync")
        f.bad?.let { sb.append("BAD").append(it) }
        var i = 0
        val fx = f.fixes.sortedBy { it.pos }
        var p = 0
        while (p < f.code.size.coerceAtMost(f.n)) {
            if (i < fx.size && fx[i].pos == p) {
                val x = fx[i++]
                sb.append(x.kind)
                    .append(
                        when (x.kind) {
                            'F' -> {
                                val t = x.v as IrFunction
                                Keys.fn(t) +
                                    constKey(t) +
                                    if (t.isInline && t.body != null)
                                        of(g.function(t).also { g.drain() })
                                    else ""
                            }
                            'I' -> of(x.v as GFn)
                            'C' -> cls(x.v as GCls)
                            'V' -> (x.v as GStatic).let { it.key + of(it.init!!) }
                            else -> x.v.toString()
                        }
                    )
            } else sb.append(f.code[p])
            sb.append(' ')
            p++
        }
        for (h in f.handlers) sb.append(h.toList())
        open.remove(f)
        if (System.getenv("OVERDUB_SYM") != null) text[f.name] = sb.toString()
        val r = sha(sb.toString())
        if (open.isEmpty()) memo[f] = r
        return r
    }

    fun cls(c: GCls): String {
        memo[c]?.let {
            return it
        }
        if (!open.add(c)) return "rec:" + c.name
        val r =
            sha(
                c.name +
                    c.nf +
                    c.flags +
                    c.sup?.let { cls(it) } +
                    c.ifaces.map { cls(it) } +
                    c.methods.map { it.key + of(it.value) } +
                    c.nativeBridge
            )
        open.remove(c)
        if (open.isEmpty()) memo[c] = r
        return r
    }
}
