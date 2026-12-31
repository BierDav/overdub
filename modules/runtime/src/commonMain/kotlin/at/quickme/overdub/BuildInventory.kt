package at.quickme.overdub

import at.quickme.overdub.op.ManifestHeader
import at.quickme.overdub.op.Op
import at.quickme.overdub.op.inventoryFile

/** Trusted link information for a build. Only the short fingerprint needs to ship in a release. */
@OverdubInternalApi
class BuildInventory private constructor(val build: String, val data: String) {
    val family = data.substringBefore('\n')
    internal val entries = HashMap<String, Int>()
    internal val native = HashMap<String, Int>()
    internal val hashes = HashMap<Int, String>()
    val fingerprint by lazy { digest(data.encodeToByteArray()) }

    init {
        for (line in data.lineSequence().drop(1)) {
            if (line.isEmpty()) continue
            val p = line.split(' ')
            val id = p.getOrNull(1)?.toIntOrNull() ?: invalid()
            when (p.first()) {
                "E" -> {
                    if (p.size != 4 || id !in 0..Op.IN_PART || entries.put(p[2], id) != null)
                        invalid()
                    hashes[id] = p[3]
                }
                "N" -> {
                    if (p.size != 3 || id !in 0..Op.IN_PART || native.put(p[2], id) != null)
                        invalid()
                }
                else -> invalid()
            }
        }
    }

    @OverdubInternalApi
    companion object {
        private fun invalid(): Nothing = throw PatchError("invalid build inventory")

        /**
         * Exact reference and delivery target for discovery. This does not verify the inventory.
         */
        fun targetOf(lines: List<String>): Pair<String, String>? {
            val header = ManifestHeader(lines)
            val build = header.build ?: return null
            return build to (header.family ?: build)
        }

        /**
         * Extracts the same inventory as the host compiler. Use only a trusted build's manifest.
         */
        fun fromManifest(lines: List<String>): BuildInventory {
            val header = ManifestHeader(lines)
            val build = header.build ?: invalid()
            val family = header.family ?: invalid()
            if (
                !header.complete ||
                    !Regex("[0-9a-f]{16}").matches(build) ||
                    !Regex("u[0-9a-f]{16}").matches(family) ||
                    header.storage !in setOf("embed", "external")
            )
                invalid()
            val ids = header.portable.mapTo(hashSetOf()) { it.toIntOrNull() ?: invalid() }
            val text = inventoryFile(family, lines, ids) { digest(it.encodeToByteArray()).take(16) }
            return BuildInventory(build, text).also {
                if (it.fingerprint != header.digest) invalid()
            }
        }

        /**
         * An external inventory is bound to the exact binary through a compiler-generated digest.
         */
        fun forHost(host: OverdubHost, external: ByteArray? = null): BuildInventory {
            val stored = host.inventory
            if (stored.isEmpty()) throw RequiresNewBuild("this build has no inventory")
            if (!stored.startsWith('@')) return BuildInventory(host.hostId, stored)
            if (external == null || digest(external) != stored.substringAfter(' '))
                throw RequiresNewBuild("this update needs the inventory for ${host.hostId}")
            return BuildInventory(host.hostId, external.decodeToString())
        }
    }
}

/** A slot in the reference app, identified across builds by the signature of its function. */
internal class EntrySymbol(val name: String, val hash: String, val function: Int)

internal class NativeCall(
    val function: Int,
    val offset: Int,
    val symbol: String,
    val opcode: Int?,
    val fallback: Int?,
)

/** Shared by the publisher, the dev host and the phone. Identity mapping for the reference. */
internal class Bindings(
    private val slots: Map<Int, EntrySymbol>,
    private val target: BuildInventory?,
    private val calls: List<NativeCall>,
    added: List<EntrySymbol> = emptyList(),
) {
    // A native caller may match by hash even though its newly introduced callee differs.
    val extra = added.mapNotNull { symbol ->
        val slot = target?.entries?.get(symbol.name) ?: return@mapNotNull null
        val current = target.hashes[slot]
        if (current == symbol.hash) return@mapNotNull null
        if (current == "-" || symbol.function < 0)
            throw RequiresNewBuild("this update needs a body for entry ${symbol.name}")
        slot to symbol.function
    }
    private val alternatives = calls.mapNotNullTo(hashSetOf()) { it.fallback }

    /** Other modules have exact build IDs in the contract and keep all their numbers. */
    fun entry(id: Int): Int {
        if (target == null || id < 0 || id ushr Op.PART != 0) return id
        val symbol = slots[id] ?: throw PatchError("missing entry $id")
        return target.entries[symbol.name]
            ?: if (id in alternatives && symbol.function >= 0) -1
            else throw RequiresNewBuild("this update needs entry ${symbol.name}")
    }

    fun same(id: Int, hash: String): Boolean {
        if (target == null) return slots[id]?.hash == hash
        val slot = entry(id)
        return slot >= 0 && target.hashes[slot] == hash
    }

    fun bind(module: Module) {
        if (target == null) return
        for (call in calls) {
            val code =
                if (call.function == -1) module.reinit
                else module.fns.getOrNull(call.function)?.code ?: throw PatchError("invalid call")
            if (code.isEmpty() && call.function >= 0) continue
            if (call.offset !in code.indices) throw PatchError("invalid call position")
            val local = target.native[call.symbol]
            if (local != null) {
                code[call.offset] = local
                continue
            }
            val body = call.fallback?.let { slots[it] }?.function
            val op = call.opcode
            if (
                op == null ||
                    op !in code.indices ||
                    body == null ||
                    body !in module.fns.indices ||
                    module.fns[body].code.isEmpty()
            )
                throw RequiresNewBuild("this update needs native symbol ${call.symbol}")
            code[op] =
                when (code[op]) {
                    Op.CALN -> Op.CALI
                    Op.CALNS -> Op.CALIS
                    else -> throw PatchError("invalid call opcode")
                }
            code[call.offset] = body
        }
    }
}
