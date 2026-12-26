package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.op.Op
import java.security.MessageDigest

/**
 * The archive contains an index followed by the ordinary update, in order. Only its index needs
 * signing. Each line names a slice by digest and length. Optional slices also name the entry and
 * the compiler's content hash, which is independent of literal pool numbers.
 */
internal class UniversalWriter(installed: Manifest, private val bodies: Map<Int, String>) {
    private val reference = installed.hostId
    val family = checkNotNull(installed.inventory).substringBefore(' ')
    private val symbols = installed.natives.entries.associate { it.value to it.key }
    private val relocations = StringBuilder()
    private val slots = HashMap<GFn, Int>()
    private val slices = ArrayList<Slice>()

    /** An interpreted caller, class or initializer needs this code even if a native copy exists. */
    val required = HashSet<GFn>()

    private class Slice(val start: Int, val length: Int, val match: String)

    fun entries(all: List<Pair<Int, GFn>>) {
        for ((id, f) in all) if (slots.put(f, id) != null) required.add(f)
    }

    fun function(index: Int, f: GFn, start: Int, end: Int) {
        val id = slots[f]
        val hash = bodies[id]
        if (f !in required && hash != null) slices.add(Slice(start, end - start, " $id $hash"))
        for (fix in f.fixes) if (
            fix.kind == 'N' ||
                fix.kind == 'F' && (f.code[fix.opPos] == Op.CALN || f.code[fix.opPos] == Op.CALNS)
        )
            native(index, fix.pos, f.code[fix.pos])
    }

    fun native(fn: Int, position: Int, id: Int) {
        // Other modules are pinned by the family and keep their original numbering.
        if (id ushr Op.PART == 0)
            symbols[id]?.let {
                relocations.appendLine("N $fn $position ${sha(it)}")
            }
    }

    fun file(start: Int, size: Int) {
        slices.add(Slice(start, size, ""))
    }

    fun pack(bytes: ByteArray): ByteArray {
        val index = StringBuilder("OVU1 $family $reference\n")
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(start: Int, length: Int, match: String = "") {
            if (length == 0) return
            digest.update(bytes, start, length)
            index.appendLine("${digest.digest().toHexString()} $length$match")
        }
        var offset = 0
        for (slice in slices) {
            add(offset, slice.start - offset)
            add(slice.start, slice.length, slice.match)
            offset = slice.start + slice.length
        }
        add(offset, bytes.size - offset)
        return index.append(relocations).append('\n').toString().encodeToByteArray() + bytes
    }
}
