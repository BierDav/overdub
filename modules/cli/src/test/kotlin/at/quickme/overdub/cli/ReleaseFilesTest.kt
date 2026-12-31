package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.PrintMessage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleaseFilesTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-release").toFile().canonicalFile
    private val from = File(dir, "from")
    private val to = File(dir, "to").apply { mkdirs() }

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun write(path: String, text: String) =
        File(from, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun zip(vararg paths: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (path in paths) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(1)
            }
        }
        return bytes.toByteArray()
    }

    @Test
    fun `another checkout gets a release at the same place, and Git does not see it`() {
        write("shared/overdub/1.4.0/android.manifest", "H\tone\n")
        write("shared/overdub/1.4.0/android.libraries", "a:b:1\n")
        write("shared/overdub/1.4.0/android.commit", "0123\n")
        write("shared/overdub/1.4.0/core/android.manifest", "H\ttwo\n")
        write("shared/overdub/1.4.0/keys", "public\n")
        write("shared/overdub/1.4.0/overdub.key", "secret")
        val (name, files) = ReleaseFiles(from).pack(File(from, "shared/overdub/1.4.0"))
        assertEquals("1.4.0", name)

        ReleaseFiles(to).unpack(name, files)
        val release = File(to, "shared/overdub/1.4.0")
        val found = release.walk().filter { it.isFile }.map { it.relativeTo(release).path }
        assertEquals(
            setOf(".gitignore", "android.commit", "android.libraries", "android.manifest", "keys") +
                "core/android.manifest",
            found.toSet(),
        )
        assertTrue(keptApps(to).all { it.isDownloaded })

        // a branch without the release, after one that has it in Git
        release
            .listFiles()
            .orEmpty()
            .filter { it.name != ".gitignore" }
            .forEach { it.deleteRecursively() }
        ReleaseFiles(to).unpack(name, files)
        assertEquals("H\ttwo\n", File(release, "core/android.manifest").readText())
        assertEquals(listOf("1.4.0"), release.parentFile.list()?.toList())
        assertEquals(listOf("1.4.0"), keptApps(to).map { it.release }.distinct())
    }

    @Test
    fun `a server cannot write anywhere else`() {
        for (path in
            listOf(
                "../overdub/1/a.manifest",
                "a/../../overdub/1/a.manifest",
                "overdub/1/../../../a.manifest",
                "/overdub/1/a.manifest",
                "overdub/2/a.manifest",
                "overdub/1/build.gradle.kts",
            )) assertFailsWith<PrintMessage>(path) { ReleaseFiles(to).unpack("1", zip(path)) }
        val two = zip("a/overdub/1/a.manifest", "b/overdub/1/a.manifest")
        assertFailsWith<PrintMessage> { ReleaseFiles(to).unpack("1", two) }
        assertFailsWith<PrintMessage> {
            ReleaseFiles(to).unpack("..", zip("overdub/../a.manifest"))
        }
        assertFailsWith<PrintMessage> { ReleaseFiles(to).unpack("1", ByteArray(0)) }
        assertEquals(emptyList(), to.list()?.toList())
        assertEquals(listOf("to"), dir.list()?.toList())
    }

    @Test
    fun `only the folder of a release can be kept`() {
        write("shared/overdub/1.4.0/notes.txt", "")
        write("shared/other/1.4.0/android.manifest", "")
        for (folder in listOf("shared/overdub/1.4.0", "shared/other/1.4.0")) {
            val e = assertFailsWith<PrintMessage> { ReleaseFiles(from).pack(File(from, folder)) }
            assertContains(e.message.orEmpty(), folder)
        }
        assertFalse(File(from, "shared/overdub/1.4.0/.gitignore").exists())
    }
}
