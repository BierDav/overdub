package at.quickme.overdub.cli

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyFileTest {
    private val first = SigningKey(newKeyPair().private) to RecoveryCode.make()
    private val backup = SigningKey(newKeyPair().private) to RecoveryCode.make()
    private val both = mapOf(KeyFile.FIRST to first, KeyFile.BACKUP to backup)

    private fun KeyFile.key(place: Int, code: RecoveryCode) = open(place, code)?.key?.encoded

    private fun public(key: Pair<SigningKey, RecoveryCode>) = key.first.publicKey

    @Test
    fun `each code opens its key and no other`() {
        val file = assertNotNull(KeyFile.read(KeyFile.seal(both).toString()))
        assertEquals(mapOf(1 to public(first), 2 to public(backup)), file.claims)
        assertContentEquals(first.first.encoded, file.key(1, first.second))
        assertContentEquals(backup.first.encoded, file.key(2, backup.second))
        assertNull(file.open(1, backup.second))
        assertNull(file.open(2, first.second))
        assertNull(file.open(1, RecoveryCode.make()))
        assertTrue(assertNotNull(file.open(1, first.second)).isOtherIntact)
        for (code in listOf(first, backup)) assertFalse(code.second.text in file.toString())
    }

    @Test
    fun `an app may have only one of the keys`() {
        for ((place, key) in both) {
            val file = assertNotNull(KeyFile.read(KeyFile.seal(mapOf(place to key)).toString()))
            assertEquals(mapOf(place to public(key)), file.claims)
            assertTrue(assertNotNull(file.open(place, key.second)).isOtherIntact)
            assertNull(file.open(3 - place, key.second))
        }
    }

    /** The server keeps the file, and somebody may have taken it over. */
    @Test
    fun `no change goes unnoticed`() {
        val text = KeyFile.seal(both).toString()
        val second = text.indexOf("key 2")
        var noticed = 0
        val inFirst = text.indexOf("key 1") until second step 7
        // each of these also decrypts the first key, and that is slow on purpose
        val inSecond = second until text.length step 43
        for (at in inFirst + inSecond) {
            val letter = text[at]
            if (letter.isWhitespace()) continue
            val changed = text.replaceRange(at, at + 1, if (letter == 'A') "B" else "A")
            val file = KeyFile.read(changed)
            noticed++
            if (file == null) continue
            val opened = file.open(1, first.second)
            if (at < second)
                // one half of its checksum is only about the keys after it
                assertTrue(opened == null || !opened.isOtherIntact, "at $at")
            else {
                // the first key is still good, and its code says that the other one is not
                assertFalse(assertNotNull(opened, "at $at").isOtherIntact, "at $at")
                val other = file.open(2, backup.second)
                assertTrue(other == null || !other.isOtherIntact, "at $at")
            }
        }
        assertTrue(noticed > 50)
    }

    @Test
    fun `a key that was removed or swapped is noticed`() {
        val text = KeyFile.seal(both).toString()
        val alone = assertNotNull(KeyFile.read(text.substringBefore("key 2")))
        assertFalse(assertNotNull(alone.open(1, first.second)).isOtherIntact)
        // from an older file of the same app, with the same code
        val older =
            KeyFile.seal(
                    mapOf(1 to first, 2 to (SigningKey(newKeyPair().private) to backup.second))
                )
                .toString()
        val mixed = text.substringBefore("key 2") + "key 2" + older.substringAfter("key 2")
        val swapped = assertNotNull(KeyFile.read(mixed))
        assertFalse(assertNotNull(swapped.open(1, first.second)).isOtherIntact)
        // the first one as the backup key
        val other = text.substringBefore("key 2").replace("key 1", "key 2")
        assertNull(assertNotNull(KeyFile.read(other)).open(2, first.second))
    }

    @Test
    fun `what is no such file is refused`() {
        val text = KeyFile.seal(mapOf(1 to first)).toString()
        val entry = text.substring(text.indexOf("key 1"))
        for (wrong in
            listOf(
                "",
                "<html>",
                text.replace("keys 1", "keys 2"),
                text.substringBefore("key 1"),
                text + entry,
                text.replace("key 1", "key 3"),
                text.replace("checksum", "sum"),
                text.replace("-----END ENCRYPTED PRIVATE KEY-----", ""),
                text + "#".repeat(KeyFile.MAX_SIZE),
            )) assertNull(KeyFile.read(wrong), wrong)
        // it went through a mail program or an editor of Windows
        assertNotNull(assertNotNull(KeyFile.read(text.replace("\n", "\r\n"))).open(1, first.second))
    }

    /** Somebody will open it in ten years. What this file has must never change. */
    @Test
    fun `the first version of the file still opens`() {
        val file = assertNotNull(KeyFile.read(resource("overdub.keys")))
        val codes = resource("overdub.keys.codes").lines().map(RecoveryCode::read)
        for (place in 1..2) {
            val opened = assertNotNull(file.open(place, assertNotNull(codes[place - 1])))
            assertTrue(opened.isOtherIntact)
            assertEquals(file.claims[place], opened.key.publicKey)
        }
    }

    private fun resource(name: String) = assertNotNull(javaClass.getResource("/$name")).readText()

    @Test
    fun `openssl opens it with the code as it is shown`() {
        val dir = kotlin.io.path.createTempDirectory("overdub-openssl").toFile()
        try {
            val file = File(dir, "overdub.keys")
            file.writeText(KeyFile.seal(both).toString())
            val command = listOf("openssl", "pkcs8", "-in", file.path, "-passin", "stdin")
            val process =
                try {
                    ProcessBuilder(command).redirectErrorStream(true).start()
                } catch (e: java.io.IOException) {
                    // CI has it, see docs/testing.md
                    if (System.getenv("CI") != null) throw e
                    println("no openssl here: ${e.message}")
                    return
                }
            process.outputStream.use { it.write("${first.second.text}\n".toByteArray()) }
            val key = process.inputStream.readBytes().decodeToString()
            assertEquals(0, process.waitFor(), key)
            File(dir, "overdub.key").writeText(key)
            val read = SigningKey.read(File(dir, "overdub.key").toPath())
            assertEquals(0, read.placeIn(listOf(public(first))))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a code survives how people write it, and a mistake is noticed`() {
        val code = RecoveryCode.make()
        assertTrue(Regex("([0-9A-HJKMNP-TV-Z]{4}-){6}[0-9A-HJKMNP-TV-Z]{4}").matches(code.text))
        assertNotEquals(code.text, RecoveryCode.make().text)
        assertFalse(code.text in "$code")
        val written = code.text.lowercase().replace('0', 'o').replace('1', 'l').replace("-", " ")
        assertEquals(code.text, RecoveryCode.read(" $written\n")?.text)
        assertNull(RecoveryCode.read(code.text.dropLast(1)))
        assertNull(RecoveryCode.read(""))
        // two check characters miss about one of 1,000
        val letters = code.text.replace("-", "")
        val missed =
            letters.indices.count { at ->
                val other = if (letters[at] == '7') "8" else "7"
                RecoveryCode.read(letters.replaceRange(at, at + 1, other)) != null
            }
        assertTrue(missed <= 1, "$missed")
    }
}
