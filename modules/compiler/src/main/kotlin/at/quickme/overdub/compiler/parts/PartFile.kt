package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.codegen.Callee
import at.quickme.overdub.compiler.codegen.Ext
import at.quickme.overdub.compiler.codegen.Fix
import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.isOverridable
import at.quickme.overdub.compiler.patch.ModuleFiles
import at.quickme.overdub.compiler.patch.PatchFile
import at.quickme.overdub.compiler.patch.PatchText
import at.quickme.overdub.compiler.patch.ReloadItem
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.IdentityHashMap
import org.jetbrains.kotlin.ir.declarations.IrFunction

/**
 * The file in which a module keeps its [Part] until the module that starts the app needs it. Only
 * the build that wrote it reads it, so its format can change with every version.
 */
internal object PartFile {
    private const val MAGIC = "OVERDUB-PART"

    /** Lines of the manifest that other modules need. */
    private val NEEDED =
        setOf(
            "H",
            "V",
            "m",
            "Z",
            "N",
            "n",
            "B",
            "s",
            "@",
            "D",
            "A",
            "L",
            "a",
            "c",
            "d",
            "E",
            "I",
            "T",
            "j",
        )

    fun isOne(file: File) =
        file.length() > MAGIC.length &&
            file.inputStream().use { it.readNBytes(MAGIC.length).decodeToString() } == MAGIC

    /**
     * @param names what others can refer to
     * @param patched the names of the changed functions, see [Part.isPatched]
     * @param direct see [Part.isDirect]
     * @param code what the update has for a function of the module
     */
    fun write(
        file: File,
        part: Part,
        names: Map<String, Any>,
        patched: Set<String>,
        direct: Set<String>,
        code: (IrFunction) -> GFn,
    ) {
        val natives = part.installed.natives
        val w = Writer { f ->
            // `Link` only looks at it where the call does not go through the app
            val key = Keys.fn(f)
            val isInApp = "call:$key" in natives && !(f.isInline && f.body != null)
            if (isInApp && key !in patched && key !in direct) null else code(f)
        }
        val body = ByteArrayOutputStream()
        with(w) {
            val o = DataOutputStream(body)
            o.many(names.entries) { (name, x) ->
                o.text(name)
                o.reference(x)
            }
            o.many(patched) { o.text(it) }
            o.many(direct) { o.text(it) }
            o.many(part.entries) {
                o.writeInt(it.id)
                o.writeInt(id(it.code))
                o.text(it.where)
            }
            o.many(part.reinit) { (a, b, c) -> listOf(a, b, c).forEach(o::writeInt) }
            o.many(part.versions) {
                o.text(it.member)
                o.textOrNull(it.cls)
                o.writeBoolean(it.ofInterface)
                o.writeInt(it.depth)
                o.writeInt(id(it.code))
            }
            o.many(part.looks) {
                o.text(it.key)
                o.writeInt(it.id)
                o.writeInt(it.code?.let(::id) ?: -1)
                o.textOrNull(it.why)
                o.many(it.types) { t -> o.text(t) }
            }
            o.many(part.texts) {
                o.text(it.path)
                o.writeLong(it.offset)
                o.writeLong(it.size)
                o.writeInt(it.record.size)
                o.write(it.record)
            }
            o.many(part.files) {
                o.text(it.path)
                o.text(it.label)
                o.writeInt(it.content.size)
                o.write(it.content)
                o.writeBoolean(it.isRemoved)
                o.writeBoolean(it.needsDisk)
            }
            o.many(part.stateless) { o.text(it) }
            o.many(listOfNotNull(part.resources)) { it.write(o) }
            o.many(part.reload) { it.write(o) }
            o.many(part.affectedUses) { o.text(it) }
        }
        val all = w.finish()
        file.absoluteFile.parentFile.mkdirs()
        DataOutputStream(file.outputStream().buffered()).use { o ->
            o.writeBytes(MAGIC)
            o.many(part.installed.lines.filter { it.substringBefore('\t') in NEEDED }) {
                o.text(it)
            }
            o.many(part.exports.lines()) { o.text(it) }
            o.many(part.moreForJava.lines()) { o.text(it) }
            o.many(part.classes.entries) { (name, supers) ->
                o.text(name)
                o.many(supers) { o.text(it) }
            }
            o.many(part.content.entries) { (name, content) ->
                o.text(name)
                o.textOrNull(content.old)
                o.textOrNull(content.now)
            }
            o.writeBoolean(part.replaces)
            o.many(part.saves) { o.text(it) }
            o.writeBoolean(part.isBroken)
            o.text(part.report)
            o.many(part.errors) { o.text(it) }
            o.write(all)
            body.writeTo(o)
        }
    }

    fun read(file: File, full: Manifest? = null): Part =
        DataInputStream(file.inputStream().buffered()).use { i ->
            i.skipNBytes(MAGIC.length.toLong())
            val lines = i.many { i.text() }
            val installed = full ?: Manifest(lines)
            val part = Part(installed, Exports.of(i.many { i.text() }))
            part.moreForJava = Exports.of(i.many { i.text() })
            part.classes = i.many { i.text() to i.many { i.text() }.toSet() }.toMap()
            part.content = i.many { i.text() to Content(i.textOrNull(), i.textOrNull()) }.toMap()
            part.replaces = i.readBoolean()
            part.saves = i.many { i.text() }.toSet()
            part.isBroken = i.readBoolean()
            part.report = i.text()
            part.errors = i.many { i.text() }
            val r = Reader(i, part)
            val names = i.many { i.text() to r.reference() }.toMap()
            part.names = names
            val patched = i.many { i.text() }.toSet()
            part.isPatched = { key, _ -> key in patched }
            val direct = i.many { i.text() }.toSet()
            part.isDirect = { key, _ -> key in direct }
            part.entries += i.many { Entry(i.readInt(), r.fns[i.readInt()], i.text()) }
            part.reinit += i.many { Triple(i.readInt(), i.readInt(), i.readInt()) }
            part.versions = i.many {
                Version(
                    i.text(),
                    i.textOrNull(),
                    i.readBoolean(),
                    i.readInt(),
                    r.fns[i.readInt()],
                )
            }
            part.looks = i.many {
                Look(
                    i.text(),
                    i.readInt(),
                    r.fns.getOrNull(i.readInt()),
                    i.textOrNull(),
                    i.many { i.text() }.toSet(),
                )
            }
            part.texts = i.many {
                PatchText(
                    i.text(),
                    i.readLong(),
                    i.readLong(),
                    ByteArray(i.readInt()).also(i::readFully),
                )
            }
            part.files = i.many {
                PatchFile(
                    i.text(),
                    i.text(),
                    ByteArray(i.readInt()).also(i::readFully),
                    i.readBoolean(),
                    i.readBoolean(),
                )
            }
            part.stateless = i.many { i.text() }.toSet()
            part.resources = i.many { ModuleFiles.read(i) }.firstOrNull()
            part.reload = i.many { ReloadItem.read(i) }
            part.affectedUses = i.many { i.text() }.toSet()
            part
        }

    /** Gives everything that can be reached a number, and writes it in this order. */
    private class Writer(private val code: (IrFunction) -> GFn?) {
        private val fnIds = IdentityHashMap<GFn, Int>()
        private val clsIds = IdentityHashMap<GCls, Int>()
        private val staticIds = IdentityHashMap<GStatic, Int>()
        private val fns = ArrayList<GFn>()
        private val classes = ArrayList<GCls>()
        private val statics = ArrayList<GStatic>()

        fun id(f: GFn): Int = fnIds.getOrPut(f) { fns.add(f).let { fns.size - 1 } }

        private fun id(c: GCls): Int =
            clsIds.getOrPut(c) { classes.add(c).let { classes.size - 1 } }

        private fun id(s: GStatic): Int =
            staticIds.getOrPut(s) { statics.add(s).let { statics.size - 1 } }

        fun DataOutputStream.reference(x: Any) {
            when (x) {
                is GFn -> {
                    writeByte('I'.code)
                    writeInt(id(x))
                }
                is GCls -> {
                    writeByte('C'.code)
                    writeInt(id(x))
                }
                is GStatic -> {
                    writeByte('V'.code)
                    writeInt(id(x))
                }
                else -> error("reference to $x")
            }
        }

        fun finish(): ByteArray {
            val f = ByteArrayOutputStream()
            val c = ByteArrayOutputStream()
            val s = ByteArrayOutputStream()
            var a = 0
            var b = 0
            var d = 0
            while (a < fns.size || b < classes.size || d < statics.size) {
                while (a < fns.size) DataOutputStream(f).function(fns[a++])
                while (b < classes.size) DataOutputStream(c).cls(classes[b++])
                while (d < statics.size) DataOutputStream(s).static(statics[d++])
            }
            val all = ByteArrayOutputStream()
            val o = DataOutputStream(all)
            listOf(fns.size, classes.size, statics.size).forEach(o::writeInt)
            for (x in listOf(f, c, s)) x.writeTo(o)
            return all.toByteArray()
        }

        private fun DataOutputStream.ext(x: Ext?) {
            textOrNull(x?.name)
            if (x != null) text(x.member)
        }

        private fun DataOutputStream.function(f: GFn) {
            text(f.name)
            many(f.pk) { writeInt(it) }
            writeInt(f.ret)
            writeBoolean(f.suspend)
            ext(f.ext)
            textOrNull(f.bad ?: if (f.n == 0 && f.ext == null) "not compiled" else null)
            if (f.ext != null || f.bad != null || f.n == 0) return
            textOrNull(f.lacks)
            writeBoolean(f.sync)
            writeInt(f.nregs)
            many(f.code.asList()) { writeInt(it) }
            many(f.handlers) { h -> many(h.asList()) { writeInt(it) } }
            textOrNull(f.file)
            writeInt(f.firstLine)
            many(f.lines) { l -> l.forEach(::writeInt) }
            for (m in listOf(f.groupKeys, f.callFlags)) many(m.entries) { (k, v) ->
                writeInt(k)
                writeInt(v)
            }
            many(f.fixes) { x ->
                writeByte(x.kind.code)
                writeInt(x.pos)
                writeInt(x.opPos)
                when (val v = x.v) {
                    is String -> text(v)
                    is Long -> writeLong(v)
                    is GFn -> writeInt(id(v))
                    is GCls -> writeInt(id(v))
                    is GStatic -> writeInt(id(v))
                    is IrFunction ->
                        callee(
                            Callee(
                                    Keys.fn(v),
                                    false,
                                    v.isInline && v.body != null,
                                    v.isOverridable(),
                                )
                                .also { it.code = code(v) }
                        )
                    is Callee -> callee(v)
                    else -> error("fix ${x.kind}")
                }
                if (x.kind == 'N') textOrNull(x.owner)
            }
        }

        private fun DataOutputStream.callee(c: Callee) {
            text(c.key)
            for (b in listOf(c.other, c.inline, c.overridable)) writeBoolean(b)
            writeInt(c.code?.let(::id) ?: -1)
        }

        private fun DataOutputStream.cls(c: GCls) {
            text(c.name)
            ext(c.ext)
            if (c.ext != null) return
            writeInt(c.sup?.let(::id) ?: -1)
            many(c.ifaces) { writeInt(id(it)) }
            writeInt(c.nf)
            writeInt(c.flags)
            many(c.cells) { writeInt(it) }
            writeBoolean(c.isDeclared)
            textOrNull(c.annotated)
            for (m in listOf(c.methods, c.bridge)) many(m.entries) { (k, f) ->
                text(k)
                writeInt(id(f))
            }
        }

        private fun DataOutputStream.static(s: GStatic) {
            text(s.key)
            ext(s.ext)
            if (s.ext == null) writeInt(id(s.init!!))
        }
    }

    private class Reader(private val i: DataInputStream, private val part: Part) {
        val fns: List<GFn>
        private val classes: List<GCls>
        private val statics: List<GStatic>

        /** Runs when everything has an object: code can refer to what comes later. */
        private val later = ArrayList<() -> Unit>()

        init {
            val (a, b, c) = List(3) { i.readInt() }
            fns = List(a) { function() }
            classes = List(b) { cls() }
            statics = List(c) { static() }
            later.forEach { it() }
        }

        fun reference(): Any {
            val kind = i.readByte().toInt().toChar()
            val n = i.readInt()
            return if (kind == 'I') fns[n] else if (kind == 'C') classes[n] else statics[n]
        }

        private fun ext(): Ext? = i.textOrNull()?.let { Ext(it, i.text()) }

        private fun function(): GFn {
            val f = GFn(i.text(), i.many { i.readInt() }, i.readInt(), i.readBoolean())
            f.part = part
            f.ext = ext()
            f.bad = i.textOrNull()
            if (f.ext != null || f.bad != null) return f
            f.lacks = i.textOrNull()
            f.sync = i.readBoolean()
            f.nregs = i.readInt()
            f.code = i.many { i.readInt() }.toIntArray()
            f.n = f.code.size
            f.handlers += i.many { i.many { i.readInt() }.toIntArray() }
            f.file = i.textOrNull()
            f.firstLine = i.readInt()
            f.lines += i.many { intArrayOf(i.readInt(), i.readInt()) }
            for (m in listOf(f.groupKeys, f.callFlags)) i.many { m[i.readInt()] = i.readInt() }
            i.many { fix(f) }
            return f
        }

        private fun fix(f: GFn) {
            val kind = i.readByte().toInt().toChar()
            val pos = i.readInt()
            val op = i.readInt()
            val value: () -> Any =
                when (kind) {
                    'S',
                    'N',
                    'K' -> i.text().let { { it } }
                    'L' -> i.readLong().let { { it } }
                    'F' -> callee()
                    'I' -> i.readInt().let { { fns[it] } }
                    'C' -> i.readInt().let { { classes[it] } }
                    'V' -> i.readInt().let { { statics[it] } }
                    else -> error("fix $kind")
                }
            val owner = if (kind == 'N') i.textOrNull() else null
            later.add { f.fixes.add(Fix(pos, kind, value(), op).also { it.owner = owner }) }
        }

        private fun callee(): () -> Any {
            val c = Callee(i.text(), i.readBoolean(), i.readBoolean(), i.readBoolean())
            val code = i.readInt()
            return { c.also { it.code = fns.getOrNull(code) } }
        }

        private fun cls(): GCls {
            val c = GCls(i.text(), null)
            c.part = part
            c.ext = ext()
            if (c.ext != null) return c
            val sup = i.readInt()
            val ifaces = i.many { i.readInt() }
            c.nf = i.readInt()
            c.flags = i.readInt()
            c.cells += i.many { i.readInt() }
            c.isDeclared = i.readBoolean()
            c.annotated = i.textOrNull()
            for (m in listOf(c.methods, c.bridge)) i.many { m[i.text()] = fns[i.readInt()] }
            later.add {
                c.sup = classes.getOrNull(sup)
                ifaces.mapTo(c.ifaces) { classes[it] }
            }
            return c
        }

        private fun static(): GStatic {
            val s = GStatic(i.text())
            s.ext = ext()
            if (s.ext == null) s.init = fns[i.readInt()]
            return s
        }
    }
}

internal fun DataOutputStream.text(s: String) {
    val bytes = s.encodeToByteArray()
    writeInt(bytes.size)
    write(bytes)
}

internal fun DataInputStream.text() = ByteArray(readInt()).also(::readFully).decodeToString()

internal fun DataOutputStream.textOrNull(s: String?) {
    writeBoolean(s != null)
    if (s != null) text(s)
}

internal fun DataInputStream.textOrNull() = if (readBoolean()) text() else null

internal fun <T> DataOutputStream.many(all: Collection<T>, one: (T) -> Unit) {
    writeInt(all.size)
    all.forEach(one)
}

internal fun <T> DataInputStream.many(one: () -> T): List<T> = List(readInt()) { one() }
