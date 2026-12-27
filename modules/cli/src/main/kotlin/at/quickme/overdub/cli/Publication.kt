package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.PrintMessage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

/** Only files actually written by a completed update may be signed without naming them. */
internal class Publication(private val root: File) {
    private val record = File(root, "build/overdub/publish.txt")
    private val lines = mutableListOf<String>()

    fun begin() {
        Files.deleteIfExists(record.toPath())
    }

    fun add(file: File, bytes: ByteArray) {
        val path = file.relativeTo(root).invariantSeparatorsPath
        require('\n' !in path && '\r' !in path)
        lines += "${hash(bytes)} $path"
    }

    fun finish() {
        if (lines.isEmpty()) return
        record.parentFile.mkdirs()
        val tmp = Files.createTempFile(record.parentFile.toPath(), "publish", ".tmp")
        try {
            Files.write(tmp, lines)
            Files.move(tmp, record.toPath(), ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun files(preview: Boolean, rollout: Boolean): List<UpdateFile> {
        val extension = if (preview) ".ovu" else ".ovd"
        val apps = mutableSetOf<File>()
        val files =
            try {
                if (!record.isFile) missing()
                record
                    .readLines()
                    .filter { it.endsWith(extension) }
                    .map { line ->
                        val path = line.substringAfter(' ')
                        val file = File(root, path).canonicalFile
                        val output = file.parentFile.parentFile
                        val updates = if (preview) output.parentFile else output
                        if (
                            !file.toPath().startsWith(root.toPath()) ||
                                !updates.endsWith("build/overdub/updates") ||
                                (preview && output.name != "archives") ||
                                !file.isFile
                        )
                            missing()
                        apps.add(updates)
                        val bytes = file.readBytes()
                        if (hash(bytes) != line.substringBefore(' ')) missing()
                        UpdateFile.parse(bytes)
                    }
            } catch (_: IOException) {
                missing()
            }
        if (files.isEmpty()) missing()
        if (rollout && apps.size > 1)
            throw PrintMessage(
                "A rollout is for one app. Pass the update files for that app.",
                1,
                true,
            )
        return files
    }

    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private fun missing(): Nothing =
        throw PrintMessage(
            "No matching, intact updates. Run `overdub update` again or pass the files explicitly.",
            1,
            true,
        )
}
