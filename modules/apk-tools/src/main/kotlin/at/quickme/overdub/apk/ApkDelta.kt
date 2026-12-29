package at.quickme.overdub.apk

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** The packed content of one file in an APK. Signing and aligning an APK leave it as it is. */
data class ApkPart(val offset: Long, val size: Int, val sha256: String)

/** What the deployment server has already. [id] says which APK it is. */
class ApkBase(val id: String, val parts: List<ApkPart>) {
    override fun toString() =
        (listOf(id) + parts.map { "${it.offset} ${it.size} ${it.sha256}" }).joinToString("\n")

    companion object {
        fun of(text: String): ApkBase {
            val lines = text.lines()
            val parts =
                lines.drop(1).map { line ->
                    val (offset, size, sha256) = line.split(' ')
                    ApkPart(offset.toLong(), size.toInt(), sha256)
                }
            return ApkBase(lines.first(), parts)
        }
    }
}

/**
 * An APK as the difference to another one. Two builds of an app have nearly everything in common,
 * most of all the native libraries.
 *
 * It is a list of pieces: `0`, a length and the bytes, or `1`, an offset and a length in the other
 * APK. What comes out has to be compared with the hash of the whole.
 */
object ApkDelta {
    private const val BYTES = 0
    private const val COPY = 1
    /** Smaller ones would not be worth a line in the list. */
    private const val MIN_SIZE = 256
    /** Of all files. Element X has 0.2 MB, and it has to fit into the memory of a server. */
    private const val MAX_LIST = 16 * 1024 * 1024
    private const val END = 0x06054b50
    private const val END_SIZE = 22
    private const val ENTRY = 0x02014b50
    private const val ENTRY_SIZE = 46
    private const val HEADER = 0x04034b50
    private const val HEADER_SIZE = 30

    /**
     * All but the smallest. Empty if [apk] is none that this can read. Then all of it counts as
     * new.
     */
    fun parts(apk: File): List<ApkPart> =
        RandomAccessFile(apk, "r").use { file ->
            val found = file.entries().sortedBy { it.first }
            var end = 0L
            found.mapNotNull { (offset, size) ->
                // overlapping entries could make this read the file again and again
                if (offset < end || offset + size > file.length()) return@use emptyList()
                end = offset + size
                if (size < MIN_SIZE) null else ApkPart(offset, size, file.digest(offset, size))
            }
        }

    /** Where the content of each file is: the offset and the size. */
    private fun RandomAccessFile.entries(): List<Pair<Long, Int>> {
        val tail =
            read(
                maxOf(0, length() - END_SIZE - 0xffff),
                minOf(length(), END_SIZE + 0xffffL).toInt(),
            )
        val end =
            (tail.limit() - END_SIZE downTo 0).firstOrNull { tail.getInt(it) == END }
                ?: return emptyList()
        val count = tail.getShort(end + 10).toInt() and 0xffff
        val size = tail.getInt(end + 12)
        val start = tail.getInt(end + 16).toLong() and 0xffffffffL
        if (size !in 0..MAX_LIST || start + size > length()) return emptyList()
        val list = read(start, size)
        var at = 0
        return List(count) {
            if (at + ENTRY_SIZE > size || list.getInt(at) != ENTRY) return emptyList()
            val packed = list.getInt(at + 20)
            val header = list.getInt(at + 42).toLong() and 0xffffffffL
            at +=
                ENTRY_SIZE + listOf(28, 30, 32).sumOf { list.getShort(at + it).toInt() and 0xffff }
            if (packed < 0 || header + HEADER_SIZE > length()) return emptyList()
            val local = read(header, HEADER_SIZE)
            if (local.getInt(0) != HEADER) return emptyList()
            val names = listOf(26, 28).sumOf { local.getShort(it).toInt() and 0xffff }
            header + HEADER_SIZE + names to packed
        }
    }

    private fun RandomAccessFile.read(offset: Long, size: Int): ByteBuffer {
        seek(offset)
        return ByteBuffer.wrap(ByteArray(size).also(::readFully)).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun RandomAccessFile.digest(offset: Long, size: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        pieces(offset, size.toLong()) { bytes, n -> digest.update(bytes, 0, n) }
        return digest.digest().toHexString()
    }

    private fun RandomAccessFile.pieces(offset: Long, size: Long, use: (ByteArray, Int) -> Unit) {
        seek(offset)
        val buffer = ByteArray(minOf(size, 64 * 1024).toInt())
        var left = size
        while (left > 0) {
            val n = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw EOFException()
            use(buffer, n)
            left -= n
        }
    }

    /** @param base the parts of the other APK */
    fun write(apk: File, base: List<ApkPart>, to: OutputStream) {
        val known = base.associateBy { it.sha256 to it.size }
        val out = DataOutputStream(BufferedOutputStream(to))
        RandomAccessFile(apk, "r").use { file ->
            var done = 0L
            fun bytes(until: Long) {
                while (done < until) {
                    val n = minOf(until - done, Int.MAX_VALUE.toLong())
                    out.writeByte(BYTES)
                    out.writeInt(n.toInt())
                    file.pieces(done, n) { bytes, count -> out.write(bytes, 0, count) }
                    done += n
                }
            }
            for (part in parts(apk)) {
                val same = known[part.sha256 to part.size] ?: continue
                bytes(part.offset)
                out.writeByte(COPY)
                out.writeLong(same.offset)
                out.writeInt(same.size)
                done += part.size
            }
            bytes(file.length())
        }
        out.flush()
    }

    /** @param sha256 of the whole, without which the result would be anything */
    fun read(delta: InputStream, base: File, to: File, sha256: String) {
        val input = DataInputStream(delta.buffered())
        try {
            RandomAccessFile(base, "r").use { other ->
                to.outputStream().buffered().use { out ->
                    var total = 0L
                    while (true) {
                        val kind = input.read()
                        if (kind < 0) break
                        require(kind == BYTES || kind == COPY) { "Unknown piece" }
                        val offset = if (kind == COPY) input.readLong() else 0
                        val size = input.readInt()
                        total += size
                        require(size >= 0 && total <= ApkRelease.MAX_SIZE) {
                            "The APK is too large"
                        }
                        if (kind == COPY) {
                            require(offset >= 0 && offset <= other.length() - size) {
                                "No such part"
                            }
                            other.pieces(offset, size.toLong()) { bytes, n ->
                                out.write(bytes, 0, n)
                            }
                        } else {
                            val n = input.copy(size, out)
                            require(n == size) { "Incomplete APK" }
                        }
                    }
                }
            }
        } catch (e: EOFException) {
            throw IllegalArgumentException("Incomplete APK", e)
        }
        require(ApkRelease.digest(to) == sha256) { "Damaged APK" }
    }

    private fun InputStream.copy(size: Int, out: OutputStream): Int {
        val buffer = ByteArray(minOf(size, 64 * 1024))
        var left = size
        while (left > 0) {
            val n = read(buffer, 0, minOf(left, buffer.size))
            if (n < 0) break
            out.write(buffer, 0, n)
            left -= n
        }
        return size - left
    }
}
