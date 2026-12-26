package at.quickme.overdub

/**
 * One archive for all builds of a compatible app. The publisher splits it into a signed [index] and
 * immutable pieces. The device chooses pieces before fetching any of them. A dev host authenticates
 * the index through its pinned connection instead.
 */
class UniversalUpdate
private constructor(val index: ByteArray, val family: String, val reference: String) {
    private class Piece(val digest: String, val size: Int, val entry: Int?, val hash: String?)

    private class Call(val function: Int, val offset: Int, val symbol: String)

    private val pieces = ArrayList<Piece>()
    private val calls = ArrayList<Call>()
    private val bundled = HashMap<String, ByteArray>()

    /** The files to publish, named by SHA-256. Empty for an index alone. */
    val files: Map<String, ByteArray>
        get() = bundled

    private fun read(lines: List<String>, archive: ByteArray) {
        var offset = index.size
        for (line in lines) {
            val p = line.split(' ')
            if (p[0] == "N" && p.size == 4) {
                calls += Call(p[1].number(), p[2].number(), p[3])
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

    /** The device has already compiled these entries from the same source. */
    private fun native(host: OverdubHost): Map<Int, String> {
        val lines = host.inventory.lineSequence().iterator()
        val header = lines.next()
        if (family != header.substringBefore(' '))
            throw RequiresNewBuild("this update needs a different app build")
        val ids = header.substringAfter(' ').split(',').filter { it.isNotEmpty() }
        val hashes = lines.next().split(',')
        return ids.mapIndexed { i, id -> id.number() to hashes[i] }.toMap()
    }

    /** Digests required on this device. A caller can use this for a custom transport or cache. */
    fun required(host: OverdubHost): Set<String> {
        val local = native(host)
        return pieces
            .filterNot { it.entry != null && local[it.entry] == it.hash }
            .mapTo(linkedSetOf()) { it.digest }
    }

    /** For inspection by the publisher. */
    fun unpack(file: (String) -> ByteArray? = { null }): ByteArray =
        assemble(emptySet()) { bundled[it] ?: file(it) }

    /** Only for an authenticated index. For signed files use [Overdub.open]. */
    fun load(host: OverdubHost, file: (String) -> ByteArray?): Module {
        val local = native(host)
        val skip = pieces.mapNotNull { p -> p.entry?.takeIf { local[it] == p.hash } }.toSet()
        val bytes = assemble(skip) { bundled[it] ?: file(it) }
        val module = Overdub.linkUniversal(bytes, host, family, skip)
        val symbols =
            host.inventory
                .lineSequence()
                .drop(2)
                .filter { it.isNotEmpty() }
                .associate { it.substringBefore(' ') to it.substringAfter(' ').number() }
        for (call in calls) {
            val code =
                if (call.function == -1) module.reinit
                else module.fns.getOrNull(call.function)?.code ?: damaged()
            if (code.isEmpty() && call.function >= 0) continue
            if (call.offset !in code.indices) damaged()
            code[call.offset] =
                symbols[call.symbol]
                    ?: throw RequiresNewBuild(
                        "this update needs a new build with native symbol ${call.symbol}"
                    )
        }
        return module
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

    companion object {
        private val EMPTY_FUNCTION = ByteArray(7)
        private val DIGEST = Regex("[0-9a-f]{64}")
        private val FAMILY = Regex("u[0-9a-f]{16}")

        private fun damaged(): Nothing = throw PatchError("damaged universal update")

        private fun String.number() = toIntOrNull() ?: damaged()

        /** Null for an ordinary update. Throws [PatchError] for a damaged universal one. */
        fun of(bytes: ByteArray): UniversalUpdate? {
            if (bytes.size < 4 || bytes.decodeToString(0, 4) != "OVU1") return null
            val end =
                (1 until bytes.size).firstOrNull {
                    bytes[it] == 10.toByte() && bytes[it - 1] == 10.toByte()
                } ?: damaged()
            val lines = bytes.decodeToString(0, end - 1).lines()
            val header = lines.first().split(' ')
            if (header.size != 3 || !FAMILY.matches(header[1]) || !FAMILY.matches("u" + header[2]))
                damaged()
            return UniversalUpdate(bytes.copyOf(end + 1), header[1], header[2]).apply {
                read(lines.drop(1), bytes)
            }
        }
    }
}

internal expect fun digest(bytes: ByteArray): String
