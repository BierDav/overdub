package at.quickme.overdub

import at.quickme.overdub.op.Op
import kotlin.concurrent.Volatile

/** The update is damaged, not signed with the right key, or not for this app. */
@OverdubInternalApi open class PatchError(msg: String) : Exception(msg)

/** The update needs a native interface the installed build does not provide. */
@OverdubInternalApi class RequiresNewBuild(msg: String) : PatchError(msg)

/**
 * Loads updates, for the tools and tests of Overdub. Apps use [Updates], which also refuses old
 * updates and goes back from bad ones.
 */
@OverdubInternalApi
object Overdub {
    private const val MAGIC = "OVD1"
    private const val OWN = Op.REPLACES or Op.HAS_OWN

    /** The update that is installed, null if the app runs as it was shipped. */
    @Volatile
    var active: Module? = null
        private set

    /**
     * Reads an update after checking that one of [publicKeys] signed it. `overdub keygen` makes
     * them, `overdub publish` signs. Throws [PatchError] if anything is wrong. This neither knows
     * old updates nor goes back, see [Updates.accept] for that.
     */
    fun open(update: ByteArray, publicKeys: List<String>, host: OverdubHost): Module =
        open(update, publicKeys, host) { null }

    /** Verifies the index before calling [file] for any piece. */
    fun open(
        update: ByteArray,
        publicKeys: List<String>,
        host: OverdubHost,
        file: (String) -> ByteArray?,
    ): Module {
        val signed = SignedUpdate.of(update)
        if (signed.signerIn(publicKeys) < 0)
            throw PatchError("the update is not signed with a key of this app")
        UniversalUpdate.of(signed.payload)?.let {
            return it.load(host, file)
        }
        if (
            host.updateTarget != host.hostId &&
                signed.payload.contentEquals(nothing(host.updateTarget))
        )
            return parse(nothing(host.hostId), host)
        return parse(signed.payload, host)
    }

    /**
     * Reads an update without asking who made it. Whoever can hand the app an update can run code
     * in it, so outside of tests use [open].
     */
    fun parse(update: ByteArray, host: OverdubHost): Module =
        try {
            UniversalUpdate.of(update)?.load(host) { null } ?: read(Reader(update), host)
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
        // of four well-known functions, then what to set again, live, texts, groups, files and
        // lines.
        repeat(17) { number(0) }
        return out.toByteArray()
    }

    /** An update outside of its app: everything can be read, nothing can run. */
    fun inspect(update: ByteArray): Module =
        try {
            read(Reader(update), null)
        } catch (e: IndexOutOfBoundsException) {
            throw PatchError("the update is damaged: $e")
        }

    private class NoApp(override val hostId: String) : OverdubHost() {
        override val nFns = Int.MAX_VALUE

        override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("not an app")

        override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int) =
            error("not an app")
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

    internal fun linkUniversal(
        bytes: ByteArray,
        host: OverdubHost?,
        family: String,
        skip: Set<Int>,
        bindings: Bindings,
        build: String,
    ): Module =
        try {
            read(Reader(bytes), host, family, skip, bindings, build)
        } catch (e: IndexOutOfBoundsException) {
            throw PatchError("the update is damaged: $e")
        }

    /** @param app null to only look into the update */
    private fun read(
        r: Reader,
        app: OverdubHost?,
        family: String? = null,
        skip: Set<Int> = emptySet(),
        bindings: Bindings? = null,
        build: String? = null,
    ): Module {
        val (hid, label) = header(r)
        val host = app ?: NoApp(hid)
        if (hid != (family ?: host.hostId))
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
                val cells = r.ints(r.size())
                if (cells.any { it !in 0 until nf })
                    throw PatchError("the update is damaged: $n has not enough fields")
                ICls(id, n, sup, ifs, nf, fl, ms, br, cells)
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
                val lines = r.ints(r.size() * 2)
                Fn(n, pk, ret, nr, s and 1 != 0, code, h, s and 2 != 0, lines)
            }
        val nk = r.v()
        // each of them is mentioned somewhere
        if (nk !in 0..r.total) throw PatchError("the update is damaged: $nk keys")
        val si = r.ints(r.size())
        val en = entries(r.ints(r.size() * 2), skip, bindings)
        val k = r.ints(4)
        val re = r.ints(r.size() * 3)
        if (bindings != null) for (i in re.indices step 3) re[i] = bindings.entry(re[i])
        val lv = r.v()
        val texts = List(r.size()) { Text(r.str(), r.long(), r.long(), r.bytes(r.size())) }
        val groups =
            List(r.size()) {
                Group(
                    r.v(),
                    r.v().let { bindings?.entry(it) ?: it },
                    r.long(),
                    r.long(),
                    r.long(),
                    calls(r),
                    calls(r),
                )
            }
        val files = List(r.size()) { r.file() }
        places(r, strs, fns)
        val parts =
            if (lv and Op.HAS_PARTS == 0) emptyList() else List(r.size()) { r.str() to r.str() }
        if (r.left != 0) throw PatchError("the update is damaged: ${r.left} bytes too many")
        if (app != null && lv and Op.HAS_PARTS != 0) checkParts(parts, app)
        for (e in en.indices step 2) {
            val part = en[e] ushr Op.PART
            val known =
                part <= parts.size && (app == null || en[e] and Op.IN_PART < app.parts[part].nFns)
            if (!known || en[e + 1] !in fns.indices)
                throw PatchError("the update is damaged: function ${en[e]} does not exist")
        }
        return Module(
                build ?: host.hostId,
                label,
                strs,
                longs,
                fns,
                cls,
                nk,
                si,
                en,
                host,
                k[0],
                k[1],
                k[2],
                k[3],
            )
            .also {
                it.reinit = re
                it.live = lv
                it.texts = texts
                it.groups = groups
                it.parts = parts.map { (name, _) -> name }
                it.partIds = parts.map { it.second }
                it.files = files
                it.link()
            }
    }

    /** Where each function begins in the source. An update without names does not say it. */
    private fun places(r: Reader, strs: Array<String>, fns: Array<Fn>) {
        val n = r.size()
        if (n == 0) return
        if (n != fns.size) throw PatchError("the update is damaged: $n places")
        for (f in fns) {
            val file = r.v()
            if (file < 0) continue
            f.file = strs[file]
            f.firstLine = r.v()
        }
    }

    private fun entries(all: IntArray, skip: Set<Int>, bindings: Bindings?): IntArray {
        if (bindings == null) return all
        var n = 0
        for (i in all.indices step 2) {
            if (all[i] in skip) continue
            val slot = bindings.entry(all[i])
            if (slot < 0) continue
            all[n++] = slot
            all[n++] = all[i + 1]
        }
        val result = all.copyOf(n + bindings.extra.size * 2)
        for ((slot, function) in bindings.extra) {
            result[n++] = slot
            result[n++] = function
        }
        return result
    }

    /** The numbers in an update only make sense with exactly the modules it was made for. */
    private fun checkParts(parts: List<Pair<String, String>>, app: OverdubHost) {
        val own = app.parts.drop(1).map { it.part to it.hostId }
        if (parts == own) return
        val names = ((parts - own.toSet()) + (own - parts.toSet())).map { it.first }.distinct()
        throw PatchError("the update is for another build of the module ${names.joinToString()}")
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
        val parts = m.host.parts
        val t = Array(parts.size) { arrayOfNulls<Fn>(parts[it].nFns) }
        for (i in m.entries.indices step 2) t[m.entries[i] ushr Op.PART][
            m.entries[i] and Op.IN_PART] = m.fns[m.entries[i + 1]]
        // Compose keeps the texts of all modules in one place, so any of them can add one.
        val reader = parts.firstOrNull { it.takesTexts } ?: m.host
        for (x in m.texts) reader.text(x.path, x.offset, x.size, x.record)
        restore()
        if (live) saveOriginals(m)
        UpdateResources.show(m.files)
        active = m
        replaceEntries(t)
        if (live) reinit(m)
    }

    /**
     * Why [m] (null: back to the installed app) cannot take over while the app runs: objects may be
     * alive whose class or static values only one of the two versions knows. Null if it can.
     */
    fun liveProblem(m: Module?): String? {
        val a = active
        return if (m != null && m.live and Op.REPLACES != 0) "it replaces classes of the app"
        else if (
            a != null &&
                a !== m &&
                (a.live and Op.REPLACES != 0 || m != null && a.live and OWN != 0)
        )
            "the active patch has classes or values of its own"
        else null
    }

    // values of the installed app that a patch has overwritten: field setter to value
    private val saved = LinkedHashMap<Int, Pair<Any?, Long>>()

    // A getter can initialize its whole file on first access. Read all originals while the
    // incoming patch is still inactive, even when starting a scene directly at an update.
    private fun saveOriginals(m: Module) {
        if (m.reinit.isEmpty()) return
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
        }
    }

    private fun reinit(m: Module) {
        val o = arrayOfNulls<Any?>(1)
        val p = LongArray(1)
        for (i in m.reinit.indices step 3) {
            val set = m.reinit[i + 1]
            val fn = m.reinit[i]
            val v = Interp.invoke(overdubTabs!![fn ushr Op.PART][fn and Op.IN_PART]!!)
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
        replaceEntries(null)
        active = null
    }
}

/** The patch is fine, but only from the next start on. */
@OverdubInternalApi class NeedsRestart(msg: String) : Exception(msg)
