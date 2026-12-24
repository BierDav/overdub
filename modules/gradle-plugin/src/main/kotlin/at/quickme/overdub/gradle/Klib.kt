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
 * source file between them, and this leaves out the folder of the module.
 *
 * @return nothing if the table looks different from what Kotlin 2.5 writes. Then every byte counts
 */
internal fun textsWithoutRoot(table: ByteArray, folders: SourceFolders): ByteArray? {
    val out = ByteArrayOutputStream()
    val data = DataOutputStream(out)
    for (file in partsOf(table) ?: return null) {
        val texts = partsOf(file) ?: return null
        data.writeInt(texts.size)
        for (bytes in texts) {
            val source = folders.pathOf(bytes.decodeToString())
            val rest = source?.toByteArray() ?: bytes
            data.writeBoolean(source != null)
            data.writeInt(rest.size)
            data.write(rest)
        }
    }
    return out.toByteArray()
}

/** The [folders] of all modules, to find the paths of source files between other texts. */
internal class SourceFolders(folders: Collection<File> = emptyList()) {
    private val all = folders.map { it.invariantSeparatorsPath.trimEnd('/') + "/" }.distinct()
    private val outer = all.filter { folder -> all.none { it != folder && folder.startsWith(it) } }

    /**
     * [text] without the folder of its module, if it is nothing but the path of a source file.
     *
     * Gradle's build cache can have the module from another folder, so only the end of the path
     * counts. The shortest one that is a file here is the same for every folder before it.
     */
    fun pathOf(text: String): String? {
        if (!PATH.matches(text) || "://" in text) return null
        val parts = text.split('/').drop(1)
        val file =
            parts.indices
                .reversed()
                .asSequence()
                .map { parts.drop(it).joinToString("/") }
                .flatMap { end -> outer.map { it + end } }
                .firstOrNull { File(it).isFile } ?: return null
        return file.removePrefix(all.filter(file::startsWith).maxBy { it.length })
    }

    private companion object {
        val PATH = Regex("(/|[A-Za-z]:/).*\\.kt")
    }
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
