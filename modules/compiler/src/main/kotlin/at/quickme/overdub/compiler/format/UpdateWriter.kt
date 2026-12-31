package at.quickme.overdub.compiler.format

import at.quickme.overdub.op.Op
import java.io.ByteArrayOutputStream

/** OVD1 records common to the compiler and CLI. Each linker owns its numbering and reachability. */
internal open class UpdateWriter : ByteArrayOutputStream() {
    fun header(build: String, label: String) {
        write("OVD1".toByteArray())
        v(Op.FORMAT)
        text(build)
        text(label)
    }

    fun resource(path: String, offset: Long, size: Long, record: ByteArray) {
        text(path)
        long(offset)
        long(size)
        v(record.size)
        write(record)
    }

    fun group(
        key: Int,
        entry: Int,
        code: Long,
        slots: Long,
        installed: Long,
        calls: Map<Int, Int>,
        previous: Map<Int, Int>,
    ) {
        v(key)
        v(entry)
        long(code)
        long(slots)
        long(installed)
        for (table in listOf(calls, previous)) {
            v(table.size)
            for ((name, args) in table) {
                v(name)
                v(args)
            }
        }
    }

    /** The archive index needs the offset of the content after this header. */
    fun fileHeader(path: String, name: String, disk: Boolean, size: Int) {
        text(path)
        text(name)
        v(if (disk) 1 else 0)
        v(size)
    }

    /** Pairs of a position and a line, each as the distance to the one before. */
    fun lines(all: List<IntArray>) {
        v(all.size)
        var last = intArrayOf(0, 0)
        for (line in all) {
            v(line[0] - last[0])
            v(line[1] - last[1])
            last = line
        }
    }

    fun long(x: Long) {
        repeat(8) { write((x ushr (8 * it)).toInt()) }
    }

    fun text(s: String) {
        u(s.length)
        for (c in s) u(c.code)
    }

    fun v(x: Int) = u((x shl 1) xor (x shr 31))

    private fun u(x: Int) {
        var n = x
        while (n ushr 7 != 0) {
            write(n and 127 or 128)
            n = n ushr 7
        }
        write(n)
    }
}
