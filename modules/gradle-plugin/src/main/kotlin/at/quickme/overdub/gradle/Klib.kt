package at.quickme.overdub.gradle

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/** Has the texts of the code, such as constants, and in a KLIB of Kotlin 2.5 also source paths. */
internal fun isTextTable(path: String) =
    path.startsWith("default/ir") && path.endsWith("/strings.knt")

/**
 * The texts of a KLIB in a form that is the same in every folder: Kotlin writes the whole path of a
 * source file between them, and this leaves out the folder of the build.
 *
 * @param roots folders with the source of the app, with `/` between their parts
 * @return nothing if the table looks different from what Kotlin 2.5 writes. Then every byte counts
 */
internal fun textsWithoutRoot(table: ByteArray, roots: List<String>): ByteArray? {
    val prefixes = roots.map { it.trimEnd('/') + "/" }.distinct().sortedByDescending { it.length }
    val out = ByteArrayOutputStream()
    val data = DataOutputStream(out)
    for (file in partsOf(table) ?: return null) {
        val texts = partsOf(file) ?: return null
        data.writeInt(texts.size)
        for (bytes in texts) {
            val source = sourceOf(bytes.decodeToString(), prefixes)
            val rest = source?.toByteArray() ?: bytes
            data.writeBoolean(source != null)
            data.writeInt(rest.size)
            data.write(rest)
        }
    }
    return out.toByteArray()
}

/**
 * The path of a source file without the folder of the build, and nothing for every other text. A
 * constant can contain that folder as well, but hardly ever the path of a source file.
 */
private fun sourceOf(text: String, prefixes: List<String>): String? {
    if (!text.endsWith(".kt")) return null
    prefixes.firstOrNull(text::startsWith)?.let {
        return text.removePrefix(it)
    }
    // Gradle's build cache has the module from another folder, but with the same source.
    if (!text.startsWith("/") && !text.contains(":/")) return null
    return generateSequence(text.substringAfter('/')) { it.substringAfter('/', "") }
        .takeWhile { it.isNotEmpty() }
        .firstOrNull { end -> prefixes.any { File(it + end).isFile } }
}

/**
 * Reads what the compiler's `IrArrayWriter` writes: the number of parts, their sizes, the parts.
 */
private fun partsOf(bytes: ByteArray): List<ByteArray>? =
    try {
        val buffer = ByteBuffer.wrap(bytes)
        val count = buffer.getInt()
        // The compact form has a negative number, and sizes of seven bits in a byte.
        val sizes =
            if (count >= 0)
                List(count.also { require(it <= buffer.remaining() / Int.SIZE_BYTES) }) {
                    buffer.getInt()
                }
            else List((-count).also { require(it in 0..buffer.remaining()) }) { compactInt(buffer) }
        require(sizes.all { it >= 0 } && sizes.sumOf { it.toLong() } == buffer.remaining().toLong())
        sizes.map { size -> ByteArray(size).also { buffer.get(it) } }
    } catch (_: BufferUnderflowException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

private fun compactInt(buffer: ByteBuffer): Int {
    var value = 0
    for (shift in 0..28 step 7) {
        val byte = buffer.get().toInt()
        value = value or ((byte and 0x7f) shl shift)
        if (byte >= 0) return value
    }
    throw IllegalArgumentException("a size of more than 32 bits")
}
