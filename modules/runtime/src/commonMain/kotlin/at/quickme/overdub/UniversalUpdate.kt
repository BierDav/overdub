package at.quickme.overdub

import at.quickme.overdub.op.Op

/**
 * One archive for all builds of a compatible app. The publisher splits it into a signed [index] and
 * immutable pieces. The device chooses pieces before fetching any of them. A dev host authenticates
 * the index through its pinned connection instead.
 */
@OverdubInternalApi
class UniversalUpdate
private constructor(
    val index: ByteArray,
    val family: String,
    val reference: String,
) {
    private class Piece(val digest: String, val size: Int, val entry: Int?, val hash: String?)

    private val pools = ArrayList<String>()
    private val slots = HashMap<Int, EntrySymbol>()
    private val added = ArrayList<EntrySymbol>()

    private val pieces = ArrayList<Piece>()
    private val calls = ArrayList<NativeCall>()
    private val bundled = HashMap<String, ByteArray>()

    /** The files to publish, named by SHA-256. Empty for an index alone. */
    val files: Map<String, ByteArray>
        get() = bundled

    private fun read(lines: List<String>, archive: ByteArray) {
        var offset = index.size
        for (line in lines) {
            if (line.startsWith("P ")) {
                pools += line
                continue
            }
            val p = line.split(' ')
            if (p[0] == "A" && p.size == 4) {
                added += EntrySymbol(p[1], p[2], p[3].number())
                continue
            }
            if (p[0] == "E" && p.size == 5) {
                slots[p[1].number()] = EntrySymbol(p[2], p[3], p[4].number())
                continue
            }
            if (p[0] == "N" && (p.size == 4 || p.size == 6)) {
                calls +=
                    NativeCall(
                        p[1].number(),
                        p[2].number(),
                        p[3],
                        p.getOrNull(4)?.number(),
                        p.getOrNull(5)?.number(),
                    )
                continue
            }
            if (p.size != 2 && p.size != 4 || !DIGEST.matches(p[0])) damaged()
            val n = p[1].number()
            if (n <= 0) damaged()
            pieces += Piece(p[0], n, p.getOrNull(2)?.number(), p.getOrNull(3))
            if (archive.size != index.size) {
                if (n > archive.size - offset) damaged()
                val file = archive.copyOfRange(offset, offset + n)
                if (digest(file) != p[0]) damaged()
                bundled[p[0]] = file
                offset += n
            }
        }
        if (pieces.isEmpty() || offset != archive.size) damaged()
    }

    private fun bindings(build: String, inventory: BuildInventory?): Bindings {
        if (build == reference) return Bindings(slots, null, calls)
        if (inventory == null || inventory.build != build || inventory.family != family)
            throw RequiresNewBuild("this update needs a different app build")
        return Bindings(slots, inventory, calls, added)
    }

    private fun skipped(bindings: Bindings) =
        pieces.mapNotNullTo(hashSetOf()) { p ->
            p.entry?.takeIf { bindings.same(it, checkNotNull(p.hash)) }
        }

    /** Digests required on this device. A caller can use this for a custom transport or cache. */
    fun required(host: OverdubHost, file: (String) -> ByteArray? = { null }): Set<String> {
        val skip = skipped(bindings(host.hostId, inventory(host, file)))
        val needed = pieces.filterNot { it.entry in skip }.mapTo(linkedSetOf()) { it.digest }
        if (host.hostId != reference) host.inventoryHash?.let(needed::add)
        return needed
    }

    private fun inventory(host: OverdubHost, file: (String) -> ByteArray?): BuildInventory? {
        if (host.hostId == reference) return null
        if (host.updateTarget != family)
            throw RequiresNewBuild("this update needs a different app build")
        return BuildInventory.forHost(host, host.inventoryHash?.let(file))
    }

    /** For inspection by the publisher. */
    fun unpack(file: (String) -> ByteArray? = { null }): ByteArray =
        assemble(emptySet()) { bundled[it] ?: file(it) }

    /** Only for an authenticated index. For signed files use [Overdub.open]. */
    fun load(host: OverdubHost, file: (String) -> ByteArray?): Module =
        resolve(host, host.hostId, inventory(host, file), file)

    /** For a build machine without an app. The result can be serialized as an exact update. */
    fun link(target: BuildInventory? = null): Module =
        resolve(null, target?.build ?: reference, target) { null }

    /** References to constants and interpreted functions, for compacting the linked file. */
    fun references(module: Module, use: (Int, Int, Char) -> Unit) {
        for (line in pools) {
            val p = line.split(' ')
            val fn = p[1].number()
            for (name in p.drop(2)) {
                if (name.length < 2) damaged()
                use(fn, name.substring(1).number(), name.first())
            }
        }
        for (call in calls) {
            val op = call.opcode ?: continue
            val code = module.fns.getOrNull(call.function)?.code ?: damaged()
            if (code.isEmpty()) continue
            val kind = code.getOrNull(op) ?: damaged()
            if (kind == Op.CALI || kind == Op.CALIS) use(call.function, call.offset, 'I')
        }
    }

    private fun resolve(
        host: OverdubHost?,
        build: String,
        inventory: BuildInventory?,
        file: (String) -> ByteArray?,
    ): Module {
        val bindings = bindings(build, inventory)
        val skip = skipped(bindings)
        val bytes = assemble(skip) { bundled[it] ?: file(it) }
        return Overdub.linkUniversal(bytes, host, family, skip, bindings, build)
            .also(bindings::bind)
    }

    private fun assemble(skip: Set<Int>, file: (String) -> ByteArray?): ByteArray {
        val parts = pieces.map { p ->
            // Preserve the internal function numbers. Only unreferenced entry bodies are optional.
            if (p.entry in skip) EMPTY_FUNCTION
            else {
                val bytes = file(p.digest) ?: throw PatchError("missing update file ${p.digest}")
                if (bytes.size != p.size || digest(bytes) != p.digest) damaged()
                bytes
            }
        }
        val size = parts.sumOf { it.size.toLong() }
        if (size > Int.MAX_VALUE) damaged()
        val result = ByteArray(size.toInt())
        var pos = 0
        for (part in parts) {
            part.copyInto(result, pos)
            pos += part.size
        }
        return result
    }

    @OverdubInternalApi
    companion object {
        private val EMPTY_FUNCTION = ByteArray(8)
        private val DIGEST = Regex("[0-9a-f]{64}")
        private val FAMILY = Regex("u[0-9a-f]{16}")

        private fun damaged(): Nothing = throw PatchError("damaged universal update")

        private fun String.number() = toIntOrNull() ?: damaged()

        /** Null for an ordinary update. Throws [PatchError] for a damaged universal one. */
        fun of(bytes: ByteArray): UniversalUpdate? {
            if (bytes.size < 4 || bytes.decodeToString(0, 4) != "OVU2") return null
            val end =
                (1 until bytes.size).firstOrNull {
                    bytes[it] == 10.toByte() && bytes[it - 1] == 10.toByte()
                } ?: damaged()
            val lines = bytes.decodeToString(0, end - 1).lines()
            val header = lines.first().split(' ')
            if (header.size != 3 || !FAMILY.matches(header[1]) || !FAMILY.matches("u" + header[2]))
                damaged()
            return UniversalUpdate(
                    bytes.copyOf(end + 1),
                    header[1],
                    header[2],
                )
                .apply {
                    read(lines.drop(1), bytes)
                }
        }
    }
}

internal expect fun digest(bytes: ByteArray): String
