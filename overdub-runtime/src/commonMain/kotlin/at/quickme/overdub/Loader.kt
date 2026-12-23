package at.quickme.overdub
class PatchError(msg: String) : Exception(msg)

/** Patch file: 64 bytes Ed25519 signature, then the payload written by the compiler plugin. */
object Overdub {
    var active: Module? = null
        private set

    private class R(val b: ByteArray, var i: Int) {
        fun v(): Int {
            var r = 0
            var s = 0
            while (true) {
                val x = b[i++].toInt()
                r = r or ((x and 127) shl s)
                if (x and 128 == 0) return (r ushr 1) xor -(r and 1)
                s += 7
            }
        }

        fun u(): Int {
            var r = 0
            var s = 0
            while (true) {
                val x = b[i++].toInt()
                r = r or ((x and 127) shl s)
                if (x and 128 == 0) return r
                s += 7
            }
        }

        fun str(): String {
            val c = CharArray(u())
            for (k in c.indices) c[k] = u().toChar()
            return c.concatToString()
        }

        fun long(): Long {
            var r = 0L
            for (k in 0 until 8) r = r or ((b[i++].toLong() and 255) shl (8 * k))
            return r
        }

        fun ints(n: Int) = IntArray(n) { v() }

        fun bytes(n: Int) = b.copyOfRange(i, i + n).also { i += n }
    }

    fun parse(b: ByteArray, off: Int, host: OverdubHost): Module {
        val r = R(b, off)
        if (b.size < off + 8 || b.decodeToString(off, off + 4) != "OVD1")
            throw PatchError("not a patch")
        r.i = off + 4
        if (r.v() != Op.FORMAT) throw PatchError("other bytecode format")
        val hid = r.str()
        if (hid != host.hostId) throw PatchError("patch is for host $hid, this is ${host.hostId}")
        val label = r.str()
        val strs = Array(r.v()) { r.str() }
        val longs = LongArray(r.v()) { r.long() }
        val cls =
            Array(r.v()) { id ->
                val n = strs[r.v()]
                val sup = r.v()
                val ifs = r.ints(r.v())
                val nf = r.v()
                val fl = r.v()
                val ms = r.ints(r.v() * 2)
                val br = r.ints(r.v() * 2)
                ICls(id, n, sup, ifs, nf, fl, ms, br)
            }
        val fns =
            Array(r.v()) {
                val n = strs[r.v()]
                val pk = ByteArray(r.v()) { r.v().toByte() }
                val ret = r.v()
                val nr = r.v()
                val s = r.v()
                val code = r.ints(r.v())
                val h = r.ints(r.v() * 4)
                Fn(n, pk, ret, nr, s and 1 != 0, code, h, s and 2 != 0)
            }
        val nk = r.v()
        val si = r.ints(r.v())
        val en = r.ints(r.v() * 2)
        val k = r.ints(4)
        val re = r.ints(r.v() * 3)
        val lv = r.v()
        val texts = List(r.v()) { Text(r.str(), r.long(), r.long(), r.bytes(r.v())) }
        return Module(hid, label, strs, longs, fns, cls, nk, si, en, host, k[0], k[1], k[2], k[3])
            .also {
                it.reinit = re
                it.live = lv
                it.texts = texts
                it.link()
            }
    }

    /**
     * Before the UI starts, or with [live] into the running app: then changed initializers of
     * static `val`s run again.
     */
    fun install(m: Module) = install(m, false)

    fun install(m: Module, live: Boolean) {
        if (live) liveProblem(m)?.let { throw NeedsRestart(it) }
        val t = arrayOfNulls<Fn>(m.host.nFns)
        for (i in m.entries.indices step 2) t[m.entries[i]] = m.fns[m.entries[i + 1]]
        for (x in m.texts) m.host.text(x.path, x.offset, x.size, x.record)
        restore()
        active = m
        overdubTab = t
        overdubOn = true
        if (live) reinit(m)
    }

    /**
     * Why [m] (null: back to the installed app) cannot take over while the app runs: objects may be
     * alive whose class or static values only one of the two versions knows. Null if it can.
     */
    fun liveProblem(m: Module?): String? {
        val a = active
        return if (m != null && m.live and 1 != 0) "it replaces classes of the app"
        else if (a != null && a !== m && (a.live and 1 != 0 || m != null && a.live != 0))
            "the active patch has classes or values of its own"
        else null
    }

    // values of the installed app that a patch has overwritten: field setter to value
    private val saved = LinkedHashMap<Int, Pair<Any?, Long>>()

    private fun reinit(m: Module) {
        val o = arrayOfNulls<Any?>(1)
        val p = LongArray(1)
        for (i in m.reinit.indices step 3) {
            val set = m.reinit[i + 1]
            val get = m.reinit[i + 2]
            if (get >= 0 && set !in saved) {
                o[0] = null
                p[0] = 0L
                m.host.call(get, o, p, 0)
                saved[set] = Pair(o[0], p[0])
            }
            val v = overdubCall(m.reinit[i])
            o[0] = v
            p[0] =
                when (v) {
                    is Boolean -> if (v) 1L else 0L
                    is Byte -> v.toLong()
                    is Short -> v.toLong()
                    is Char -> v.code.toLong()
                    is Int -> v.toLong()
                    is Long -> v
                    is Float -> v.toRawBits().toLong()
                    is Double -> v.toRawBits()
                    else -> 0L
                }
            m.host.call(set, o, p, 0)
        }
    }

    private fun restore() {
        val a = active ?: return
        val o = arrayOfNulls<Any?>(1)
        val p = LongArray(1)
        for ((set, v) in saved) {
            o[0] = v.first
            p[0] = v.second
            a.host.call(set, o, p, 0)
        }
        saved.clear()
    }

    /**
     * Back to the installed app, in the running process. Throws [NeedsRestart] if objects of
     * replaced classes may be alive; without the patch file the next start is the installed app
     * anyway. [force] is for tests that run many patches in one process.
     */
    fun uninstall(force: Boolean = false) {
        if (!force) liveProblem(null)?.let { throw NeedsRestart(it) }
        restore()
        overdubOn = false
        overdubTab = null
        active = null
    }
}

/** The patch is fine, but only from the next start on. */
class NeedsRestart(msg: String) : Exception(msg)
