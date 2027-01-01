package at.quickme.overdub.cli

import at.quickme.overdub.BuildInventory
import at.quickme.overdub.Module
import at.quickme.overdub.PatchError
import at.quickme.overdub.UniversalUpdate
import at.quickme.overdub.compiler.format.UpdateWriter
import at.quickme.overdub.op.Op

/** Link once before signing, or once per dev revision for a known device. */
internal fun UniversalUpdate.forBuild(
    target: BuildInventory? = null,
    label: String? = null,
): ByteArray = LinkedUpdate(link(target), this).encode(label)

/**
 * Write the ordinary on-device format. The linker already chose the bodies, resolved calls and
 * routed entries. Drop unused bodies and constants. All code offsets remain instruction offsets, so
 * exception handlers and jumps stay valid.
 */
private class LinkedUpdate(private val module: Module, archive: UniversalUpdate) : UpdateWriter() {
    private val strings = linkedMapOf<String, Int>()
    private val longs = linkedMapOf<Long, Int>()
    private val functions = linkedMapOf<Int, Int>()

    init {
        // The archive keeps the lambdas and local functions of optional bodies in shared
        // pieces. Start from entry points and walk only the references that survived linking.
        val uses = Array(module.fns.size) { mutableListOf<Pair<Int, Char>>() }
        archive.references(module) { fn, position, kind ->
            uses.getOrNull(fn)?.add(position to kind) ?: damaged()
        }
        val todo = ArrayDeque<Int>()
        fun add(id: Int): Int =
            functions.getOrPut(id) {
                val fn = module.fns.getOrNull(id) ?: damaged()
                if (fn.code.isEmpty()) damaged()
                name(fn.name)
                fn.file?.let(::name)
                todo.addLast(id)
                functions.size
            }
        fun roots(methods: IntArray) {
            for (i in 1 until methods.size step 2) add(methods[i])
        }
        for (c in module.classes) {
            name(c.name)
            roots(c.methods)
            roots(c.bridge)
        }
        roots(module.entries)
        for (id in module.sInit) add(id)
        while (todo.isNotEmpty()) {
            val fn = todo.removeFirst()
            val code = module.fns[fn].code
            for ((position, kind) in uses[fn]) {
                val id = code.getOrNull(position) ?: damaged()
                code[position] =
                    when (kind) {
                        'I' -> add(id)
                        'S' -> name(module.strs.getOrNull(id) ?: damaged())
                        'L' ->
                            longs.getOrPut(module.longs.getOrNull(id) ?: damaged()) { longs.size }
                        else -> damaged()
                    }
            }
        }
    }

    private fun damaged(): Nothing = throw PatchError("invalid reference in universal update")

    private fun function(id: Int) = functions[id] ?: damaged()

    private fun methods(entries: IntArray) {
        v(entries.size / 2)
        for (i in entries.indices step 2) {
            v(entries[i])
            v(function(entries[i + 1]))
        }
    }

    fun encode(label: String?): ByteArray {
        val m = module
        header(m.hostId, label ?: m.label)
        // no code uses this one, see [Op.SAVES]
        val saved = listOfNotNull(m.strs.lastOrNull().takeIf { m.live and Op.SAVES != 0 })
        v(strings.size + saved.size)
        (strings.keys + saved).forEach(::text)
        v(longs.size)
        longs.keys.forEach(::long)
        v(m.classes.size)
        for (c in m.classes) {
            v(name(c.name))
            v(c.superId)
            list(c.ifaces)
            v(c.nf)
            v(c.flags)
            methods(c.methods)
            methods(c.bridge)
            list(c.volatile)
        }
        v(functions.size)
        for (id in functions.keys) {
            val f = m.fns[id]
            v(name(f.name))
            v(f.pk.size)
            for (p in f.pk) v(p.toInt())
            v(f.ret)
            v(f.nregs)
            v((if (f.suspend) 1 else 0) + (if (f.sync) 2 else 0))
            list(f.code)
            list(f.handlers, 4)
            list(f.lines, 2)
        }
        v(m.nKeys)
        v(m.sInit.size)
        m.sInit.forEach { v(function(it)) }
        methods(m.entries)
        for (key in listOf(m.kEq, m.kHash, m.kStr, m.kCmp)) v(key)
        list(m.reinit, 3)
        v(m.live)
        v(m.texts.size)
        for (t in m.texts) resource(t.path, t.offset, t.size, t.record)
        v(m.groups.size)
        for (g in m.groups) group(
            g.key,
            g.entry,
            g.code,
            g.slots,
            g.installedSlots,
            g.calls,
            g.installedCalls,
        )
        v(m.files.size)
        for (f in m.files) {
            fileHeader(f.path, f.name, f.needsDisk, f.size)
            write(f.read())
        }
        val hasLines = m.fns.any { it.file != null }
        v(if (hasLines) functions.size else 0)
        if (hasLines)
            for (id in functions.keys) {
                val file = m.fns[id].file
                v(if (file == null) -1 else name(file))
                if (file != null) v(m.fns[id].firstLine)
            }
        if (m.live and Op.HAS_PARTS != 0) {
            v(m.parts.size)
            for ((i, part) in m.parts.withIndex()) {
                text(part)
                text(m.partIds[i])
            }
        }
        return toByteArray()
    }

    private fun name(s: String) = strings.getOrPut(s) { strings.size }

    private fun list(xs: IntArray, stride: Int = 1) {
        v(xs.size / stride)
        xs.forEach(::v)
    }
}
