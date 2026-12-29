package at.quickme.overdub.apk

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ApkDeltaTest {
    private val dir = Files.createTempDirectory("delta").toFile()
    private val library = Random(1).nextBytes(400_000)
    private val code = Random(2).nextBytes(50_000)

    @AfterTest
    fun delete() {
        dir.deleteRecursively()
    }

    private fun zip(name: String, vararg files: Pair<String, ByteArray>): File {
        val file = File(dir, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, bytes) in files) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
            }
        }
        return file
    }

    private fun delta(apk: File, base: File): ByteArray =
        ByteArrayOutputStream()
            .also {
                ApkDelta.write(apk, ApkBase.of("${ApkBase("1", ApkDelta.parts(base))}").parts, it)
            }
            .toByteArray()

    private fun File.from(delta: ByteArray, base: File, hash: String = ApkRelease.digest(this)) =
        File(dir, "result").also { ApkDelta.read(delta.inputStream(), base, it, hash) }.readBytes()

    @Test
    fun `only what changed is in the difference`() {
        val before =
            zip("a", "lib/x.so" to library, "classes.dex" to code, "small" to byteArrayOf(1))
        // in another order and with another name, as after an alignment
        val after =
            zip(
                "b",
                "more" to Random(3).nextBytes(9_000),
                "small" to byteArrayOf(1),
                "lib/y.so" to library,
            )
        val delta = delta(after, before)
        assertTrue(delta.size in 9_000..10_000, "${delta.size}")
        assertContentEquals(after.readBytes(), after.from(delta, before))
        assertTrue(delta(before, before).size < 1_000)
    }

    @Test
    fun `a file that is no APK is sent as a whole`() {
        val base = zip("a", "lib/x.so" to library)
        for (bytes in listOf(byteArrayOf(), library, base.readBytes().copyOf(300_000))) {
            val file = File(dir, "b").apply { writeBytes(bytes) }
            assertEquals(emptyList(), ApkDelta.parts(file))
            assertContentEquals(bytes, file.from(delta(file, base), base))
        }
    }

    @Test
    fun `a list of files that fills the memory is not read`() {
        val file = File(dir, "a")
        val size = 17 * 1024 * 1024
        val end = java.nio.ByteBuffer.allocate(22).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        end.putInt(0x06054b50).putInt(0).putShort(0).putShort(0).putInt(size).putInt(0)
        // without a limit, the first entry would be read, and it is a right one
        val apk = zip("b", "lib/x.so" to library).readBytes()
        val start = apk.size - 22 - 54
        val entry = apk.copyOfRange(start, apk.size - 22)
        end.putShort(10, 1).putInt(16, apk.size)
        file.writeBytes(apk + entry + ByteArray(size - entry.size) + end.array())
        assertEquals(emptyList(), ApkDelta.parts(file))
    }

    @Test
    fun `nothing but the right APK comes out`() {
        val base = zip("a", "lib/x.so" to library)
        val apk = zip("b", "lib/x.so" to library, "classes.dex" to code)
        val delta = delta(apk, base)
        assertFailsWith<IllegalArgumentException>("another hash") {
            apk.from(delta, base, "0".repeat(64))
        }
        assertFailsWith<IllegalArgumentException>("another base") {
            apk.from(delta, zip("c", "x" to library + code))
        }
        assertFailsWith<IllegalArgumentException>("a part outside") {
            apk.from(delta, zip("d", "x" to code))
        }
        assertFailsWith<IllegalArgumentException>("incomplete") {
            apk.from(delta.copyOf(delta.size - 5), base)
        }
        assertFailsWith<IllegalArgumentException>("unknown") { apk.from(byteArrayOf(7), base) }
    }
}
