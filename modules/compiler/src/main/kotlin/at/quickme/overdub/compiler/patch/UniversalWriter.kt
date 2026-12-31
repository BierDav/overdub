package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.op.Op
import java.security.MessageDigest

/**
 * The archive contains an index followed by the ordinary update, in order. Only its index needs
 * signing. Each line names a slice by digest and length. Optional slices also name the entry and
 * the compiler's content hash, which is independent of literal pool numbers.
 *
 * @param mustBeSame key and content of unchanged functions that the update has no code for. A
 *   device whose app has another version of one needs a new build.
 */
internal class UniversalWriter(
    private val installed: Manifest,
    private val bodies: Map<Int, String>,
    private val fresh: List<Item>,
    private val mustBeSame: Map<String, String>,
) {
    private val reference = installed.hostId
    val family = checkNotNull(installed.family)
    private val symbols = installed.natives.entries.associate { it.value to it.key }
    private val relocations = StringBuilder()
    private val direct = HashMap<Pair<GFn, Int>, Pair<Int, Int>>()
    private val slots = HashMap<GFn, Int>()
    private val slices = ArrayList<Slice>()

    /** An interpreted caller, class or initializer needs this code even if a native copy exists. */
    val required = HashSet<GFn>()

    private class Slice(val start: Int, val length: Int, val match: String)

    fun entries(all: List<Pair<Int, GFn>>) {
        for ((id, f) in all) if (slots.put(f, id) != null) required.add(f)
        // The native wrapper on another build may call even a function no interpreted
        // caller reached. Record its hash and whether the archive contains its body.
        for (item in fresh) if (item.fn != null)
            relocations.appendLine("A ${sha(item.key)} ${item.hash} ${item.g?.id ?: -1}")
        for ((key, hash) in mustBeSame) relocations.appendLine("A ${sha(key)} $hash -1")
        val indices = all.associate { (id, f) -> id to f.id }
        for ((key, entry) in installed.functions) {
            val (id, hash) = entry
            if (id >= 0)
                relocations.appendLine(
                    "E $id ${sha(key)} ${if (id in installed.portable) hash else "-"} ${indices[id] ?: -1}"
                )
        }
    }

    /** A final Kotlin call can use the interpreted body if the device has no native entry. */
    fun direct(f: GFn, pos: Int, op: Int, key: String) {
        val slot = installed.functions[key]?.first ?: return
        if (slot in installed.portable) direct[f to pos] = op to slot
    }

    fun function(index: Int, f: GFn, start: Int, end: Int) {
        val id = slots[f]
        val hash = bodies[id]
        if (f !in required && hash != null) slices.add(Slice(start, end - start, " $id $hash"))
        val uses = StringBuilder()
        for (fix in f.fixes) {
            when {
                fix.kind == 'N' ||
                    fix.kind == 'F' &&
                        (f.code[fix.opPos] == Op.CALN || f.code[fix.opPos] == Op.CALNS) ->
                    native(index, fix.pos, f.code[fix.pos], direct[f to fix.pos])
                fix.kind == 'F' || fix.kind == 'I' -> uses.append(" I${fix.pos}")
                fix.kind == 'L' || fix.kind == 'S' -> uses.append(" ${fix.kind}${fix.pos}")
            }
        }
        for ((pos, _) in f.callFlags) uses.append(" L$pos")
        if (uses.isNotEmpty()) relocations.appendLine("P $index$uses")
    }

    fun native(fn: Int, position: Int, id: Int, fallback: Pair<Int, Int>? = null) {
        // Other modules are pinned by the family and keep their original numbering.
        if (id ushr Op.PART == 0)
            symbols[id]?.let {
                val alternative = fallback?.let { (op, slot) -> " $op $slot" }.orEmpty()
                relocations.appendLine("N $fn $position ${sha(it)}$alternative")
            }
    }

    fun file(start: Int, size: Int) {
        slices.add(Slice(start, size, ""))
    }

    fun pack(bytes: ByteArray): ByteArray {
        val index = StringBuilder("OVU2 $family $reference\n")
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
