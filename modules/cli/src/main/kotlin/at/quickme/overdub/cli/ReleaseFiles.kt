package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.PrintMessage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The files of `overdubRelease` on their way to a computer that has another checkout. They are
 * packed with their path in it, such as `shared/overdub/1.4.0/android.manifest`.
 */
internal class ReleaseFiles(private val root: File) {
    /** @return the name of the release and its files */
    fun pack(folder: File): Pair<String, ByteArray> {
        val release = folder.canonicalFile
        if (!release.toPath().startsWith(root.toPath()) || release.parentFile.name != "overdub")
            fail("$folder is not a folder such as shared/overdub/1.4.0 in $root")
        if (!NAME.matches(release.name)) fail("${release.name} cannot be the name of a release")
        val files = release.walk().filter { it.isFile && isPart(it.name) }.sorted().toList()
        if (files.none { it.parentFile == release && it.name.endsWith(".manifest") })
            fail("$folder has no manifest. `overdub release` writes it")
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (file in files) {
                zip.putNextEntry(ZipEntry(file.relativeTo(root).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) }
            }
        }
        return release.name to bytes.toByteArray()
    }

    /** Git does not see them: whoever keeps releases there on purpose has the files already. */
    fun unpack(name: String, bytes: ByteArray) {
        if (!NAME.matches(name)) fail("the server has a release with the name $name")
        val files = LinkedHashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) files[(zip.nextEntry ?: break).name] = zip.readBytes()
        }
        val path = Regex("((?:.+?/)?)overdub/${Regex.escape(name)}/.+")
        val folder = files.keys.map { path.matchEntire(it)?.groupValues?.get(1) }.distinct()
        val module = folder.singleOrNull()?.let { File(root, it).canonicalFile }
        val isRight =
            module != null &&
                module.toPath().startsWith(root.toPath()) &&
                files.keys.all { file ->
                    isPart(file) && file.split('/').none { it == ".." || it.isEmpty() }
                }
        if (!isRight) fail("the files of $name do not fit to a checkout")
        val target = File(module, "overdub/$name")
        target.parentFile.mkdirs()
        // Somebody may stop the command, and half a release would look like a whole one.
        val new = Files.createTempDirectory(target.parentFile.toPath(), ".new").toFile()
        try {
            for ((path, content) in files) {
                val file = File(new, path.substringAfter("overdub/$name/")).canonicalFile
                if (!file.toPath().startsWith(new.canonicalFile.toPath())) fail("$name has $path")
                file.parentFile.mkdirs()
                file.writeBytes(content)
            }
            File(new, MARK).writeText("*\n")
            // Git deletes what it has when it goes to an older branch, but not the mark.
            if (target.list()?.toList() == listOf(MARK)) target.deleteRecursively()
            if (!new.renameTo(target) && target.walk().none { it.name.endsWith(".manifest") })
                fail("cannot write $target")
        } finally {
            new.deleteRecursively()
        }
    }

    /** The public keys as well: without them, `overdub publish` could not check its own. */
    private fun isPart(name: String) =
        PARTS.any(name::endsWith) || name.substringAfterLast('/') == "keys"

    private fun fail(message: String): Nothing = throw PrintMessage(message, 1, true)

    companion object {
        /** Git does not see the folder with it, and `overdub update` leaves it alone. */
        const val MARK = ".gitignore"
        private val PARTS = listOf(".manifest", ".libraries", ".commit")
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,99}")
    }
}
