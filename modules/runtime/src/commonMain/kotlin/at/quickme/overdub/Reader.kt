package at.quickme.overdub

/**
 * Reads the parts of an update. A count that cannot be right fails before anything is allocated.
 */
internal class Reader(private val b: ByteArray) {
    private var i = 0

    val total: Int
        get() = b.size

    val left: Int
        get() = b.size - i

    /** A signed number of 1 to 5 bytes. */
    fun v(): Int {
        val r = u()
        return (r ushr 1) xor -(r and 1)
    }

    private fun u(): Int {
        var r = 0
        var s = 0
        while (true) {
            val x = b[i++].toInt()
            r = r or ((x and 127) shl s)
            if (x and 128 == 0) return r
            s += 7
            if (s > 28) throw PatchError("the update is damaged: number too long")
        }
    }

    /** How many parts follow, each of at least one byte. */
    fun size(): Int = checked(v())

    fun str(): String {
        val c = CharArray(checked(u()))
        for (k in c.indices) c[k] = u().toChar()
        return c.concatToString()
    }

    fun long(): Long {
        var r = 0L
        for (k in 0 until 8) r = r or ((b[i++].toLong() and 255) shl (8 * k))
        return r
    }

    fun ints(n: Int): IntArray = IntArray(checked(n)) { v() }

    fun bytes(n: Int): ByteArray = b.copyOfRange(i, i + checked(n)).also { i += n }

    /** It stays in the update, because a font can be large. */
    fun file(): ResourceFile {
        val path = str()
        val name = str()
        val needsDisk = v() == 1
        val size = size()
        return ResourceFile(path, name, needsDisk, b, i, size).also { i += size }
    }

    private fun checked(n: Int): Int {
        if (n < 0 || n > left) throw PatchError("the update is damaged: $n parts, $left bytes left")
        return n
    }
}
