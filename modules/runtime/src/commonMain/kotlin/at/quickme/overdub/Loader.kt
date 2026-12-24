package at.quickme.overdub

import at.quickme.overdub.op.Op

/** The update is damaged, not signed with the right key, or not for this app. */
class PatchError(msg: String) : Exception(msg)

/** Loads updates. The Gradle plugin generates the [OverdubHost] of an app. */
object Overdub {
    private const val MAGIC = "OVD1"

    /** The update that is installed, null if the app runs as it was shipped. */
    var active: Module? = null
        private set

    /**
     * Reads an update after checking that the owner of [publicKey] signed it. `overdub keygen`
     * makes the key, `overdub publish` signs. Throws [PatchError] if anything is wrong.
     */
    fun open(update: ByteArray, publicKey: String, host: OverdubHost): Module {
        val signed = SignedUpdate.of(update)
        if (!signed.isFrom(publicKey)) throw PatchError("the update is not signed with this key")
        return parse(signed.payload, host)
    }

    /**
     * Reads an update without asking who made it. Whoever can hand the app an update can run code
     * in it, so outside of tests use [open].
     */
    fun parse(update: ByteArray, host: OverdubHost): Module =
        try {
            read(Reader(update), host)
        } catch (e: IndexOutOfBoundsException) {
            throw PatchError("the update is damaged: $e")
        }

    /** An update without content for the app build [hostId]: with it, the app runs as shipped. */
    fun nothing(hostId: String): ByteArray {
        val out = ArrayList<Byte>()
        fun number(n: Int) {
            var x = n
            while (x ushr 7 != 0) {
                out += (x and 127 or 128).toByte()
                x = x ushr 7
            }
            out += x.toByte()
        }
        fun text(s: String) {
            number(s.length)
            s.forEach { number(it.code) }
        }
        out += MAGIC.encodeToByteArray().asList()
        number(Op.FORMAT shl 1)
        text(hostId)
        text("nothing")
        // Texts, long numbers, classes, functions, keys, static values and entries, then the keys
        // of four well-known functions, then what to set again, live, texts, groups and files.
        repeat(16) { number(0) }
        return out.toByteArray()
    }

    /** The host ID and the label of an update. */
    fun describe(update: ByteArray): Pair<String, String> =
        try {
            header(Reader(SignedUpdate.of(update).payload))
        } catch (e: IndexOutOfBoundsException) {
            throw PatchError("the update is damaged: $e")
        }

    /** The format of an update, which may be another one than [Op.FORMAT]. Null if it is none. */
    fun formatOf(update: ByteArray): Int? =
        try {
            format(Reader(SignedUpdate.of(update).payload))
        } catch (_: PatchError) {
            null
        } catch (_: IndexOutOfBoundsException) {
            null
        }

    private fun format(r: Reader): Int {
        if (r.left < 5 || r.bytes(4).decodeToString() != MAGIC) throw PatchError("not an update")
        return r.v()
    }

    private fun header(r: Reader): Pair<String, String> {
        val format = format(r)
        if (format != Op.FORMAT)
            throw PatchError("the update has format $format, this app reads ${Op.FORMAT}")
        return r.str() to r.str()
    }

    private fun read(r: Reader, host: OverdubHost): Module {
        val (hid, label) = header(r)
        if (hid != host.hostId)
            throw PatchError("the update is for app build $hid, this is ${host.hostId}")
        val strs = Array(r.size()) { r.str() }
        val longs = LongArray(r.size()) { r.long() }
        val cls =
            Array(r.size()) { id ->
                val n = strs[r.v()]
                val sup = r.v()
                val ifs = r.ints(r.size())
                if (sup !in -1 until id || ifs.any { it !in 0 until id })
                    throw PatchError("the update is damaged: $n comes before its super types")
                val nf = r.v()
                val fl = r.v()
                val ms = r.ints(r.size() * 2)
                val br = r.ints(r.size() * 2)
                ICls(id, n, sup, ifs, nf, fl, ms, br)
            }
        val fns =
            Array(r.size()) {
                val n = strs[r.v()]
                val pk = ByteArray(r.size()) { r.v().toByte() }
                val ret = r.v()
                val nr = r.v()
                val s = r.v()
                val code = r.ints(r.size())
                val h = r.ints(r.size() * 4)
                Fn(n, pk, ret, nr, s and 1 != 0, code, h, s and 2 != 0)
            }
        val nk = r.v()
        // each of them is mentioned somewhere
        if (nk !in 0..r.total) throw PatchError("the update is damaged: $nk keys")
        val si = r.ints(r.size())
        val en = r.ints(r.size() * 2)
        val k = r.ints(4)
        val re = r.ints(r.size() * 3)
        val lv = r.v()
        val texts = List(r.size()) { Text(r.str(), r.long(), r.long(), r.bytes(r.size())) }
        val groups =
            List(r.size()) {
                Group(r.v(), r.v(), r.long(), r.long(), r.long(), calls(r), calls(r))
            }
        val files = List(r.size()) { r.file() }
        if (r.left != 0) throw PatchError("the update is damaged: ${r.left} bytes too many")
        for (e in en.indices step 2) if (en[e] !in 0 until host.nFns || en[e + 1] !in fns.indices)
            throw PatchError("the update is damaged: function ${en[e]} does not exist")
        return Module(hid, label, strs, longs, fns, cls, nk, si, en, host, k[0], k[1], k[2], k[3])
            .also {
                it.reinit = re
                it.live = lv
                it.texts = texts
                it.groups = groups
                it.files = files
                it.link()
            }
    }

    private fun calls(r: Reader): Map<Int, Int> =
        r.ints(r.size() * 2).let { c -> (c.indices step 2).associate { c[it] to c[it + 1] } }

    /** Before the UI starts. */
    fun install(m: Module) = install(m, live = false)

    /**
     * With [live] into the running app: then changed initializers of static `val`s run again.
     * Throws [NeedsRestart] if objects may be alive whose class the update replaces. [force] skips
     * that check for development, where the whole UI can start again.
     */
    fun install(m: Module, live: Boolean, force: Boolean = false) {
        if (live && !force) liveProblem(m)?.let { throw NeedsRestart(it) }
        val t = arrayOfNulls<Fn>(m.host.nFns)
        for (i in m.entries.indices step 2) t[m.entries[i]] = m.fns[m.entries[i + 1]]
        for (x in m.texts) m.host.text(x.path, x.offset, x.size, x.record)
        UpdateResources.show(m.files)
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
        UpdateResources.show(emptyList())
        overdubOn = false
        overdubTab = null
        active = null
    }
}

/** The patch is fine, but only from the next start on. */
class NeedsRestart(msg: String) : Exception(msg)
