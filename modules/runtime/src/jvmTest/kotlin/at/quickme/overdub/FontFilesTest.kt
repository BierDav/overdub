package at.quickme.overdub

import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Android reads the fonts of an update from the disk. They have to be there before the UI is. */
class FontFilesTest {
    private val directory = kotlin.io.path.createTempDirectory("overdub-fonts").toFile()
    private val key =
        KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
    private val publicKey =
        Base64.getEncoder().encodeToString(key.public.encoded.takeLast(65).toByteArray())

    private val events = Events()

    @AfterTest
    fun clean() {
        Overdub.uninstall(force = true)
        directory.deleteRecursively()
    }

    private fun start(): UpdateStore {
        Overdub.uninstall(force = true)
        events.all.clear()
        val keys = TrustedKeys(listOf(publicKey))
        return UpdateStore(Folder(directory.path), keys, TestHost(), events).also { it.start() }
    }

    /** An update with a function and this font. */
    private fun update(number: Long, font: String): ByteArray {
        fun text(s: String) = byteArrayOf(s.length.toByte()) + s.encodeToByteArray()
        val file =
            text("font/a.ttf") +
                text("$font/a.ttf") +
                byteArrayOf(2, (font.length * 2).toByte()) +
                font.encodeToByteArray()
        val content = Signed.payload(1).dropLast(2).toByteArray() + byteArrayOf(2) + file + 0
        val signature =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key.private)
                update(SignedUpdate.signedPart(number, content))
                sign()
            }
        return SignedUpdate(signature, number, content).toByteArray()
    }

    private fun font(): File? = UpdateResources.at("font/a.ttf")?.onDisk()

    private fun fonts() = directory.list().orEmpty().filter { ".font" in it }.sorted()

    @Test
    fun `a font is next to its update, and goes with it`() {
        start().takes(update(1, "one"))
        assertEquals(emptyList(), fonts())
        start().confirm()
        assertEquals(listOf("1-0.font"), fonts())
        assertEquals(directory, font()?.parentFile)
        assertEquals("one", font()?.readText())

        start().takes(update(2, "two"))
        val next = start()
        assertEquals("two", font()?.readText())
        next.crashed(IllegalStateException())
        start()
        assertEquals("one", font()?.readText())
        assertEquals(listOf("1-0.font"), fonts())
    }

    @Test
    fun `a damaged font is written again`() {
        start().takes(update(1, "one"))
        start().confirm()
        assertNotNull(font()).writeText("\u0000\u0000\u0000")
        start()
        assertEquals("one", font()?.readText())
    }

    @Test
    fun `an app without room for a font runs as shipped, and tries again`() {
        start().takes(update(1, "one"))
        // nothing can be written over a folder
        val full = File(directory, "1-0.font.new/full").apply { mkdirs() }
        repeat(4) {
            val app = start()
            assertNull(Overdub.active)
            assertNull(font())
            assertContains(events.problem.orEmpty(), "cannot write the fonts of update 1")
        }
        assertTrue(full.parentFile.deleteRecursively())
        start()
        assertNull(events.problem)
        assertEquals("one", font()?.readText())
    }
}
