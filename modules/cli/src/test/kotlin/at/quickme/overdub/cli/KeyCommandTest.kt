package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.testing.test
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeyCommandTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-keys").toFile()
    private val key = File(dir, "overdub.key")
    private val backup = File(dir, "overdub.backup.key")
    private val copy = File(dir, "overdub.keys")

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    /** Somebody who keeps the codes that they see, and types [answers] before those. */
    private inner class Owner(vararg answers: String?) : Terminal {
        val codes = mutableListOf<String>()
        val questions = mutableListOf<String>()
        var shown = ""
        private val answers = answers.toMutableList()

        override fun show(text: String) {
            shown = text
            codes.clear()
            codes += CODE.findAll(text).map { it.value }
        }

        override fun ask(question: String): String? {
            questions += question
            if (answers.isNotEmpty()) return answers.removeFirst()
            return codes[if ("backup" in question) codes.lastIndex else 0]
        }
    }

    private fun run(owner: Terminal, vararg arguments: String) = overdub {
        owner
    }
        .test(arguments.toList())

    private fun publicKeys(output: String) = KEY.findAll(output).map { it.value }.toList()

    private fun release(vararg keys: String) {
        val folder = File(dir, "overdub/1.4.0").apply { mkdirs() }
        File(folder, "desktop.manifest").writeText("H\thost\n")
        File(folder, "keys").writeText(keys.joinToString("\n"))
    }

    private fun at(vararg more: String) = arrayOf("--file", copy.path, "--project", dir.path, *more)

    @Test
    fun `keygen makes keys that come back with the file and a code alone`() {
        val owner = Owner()
        val made = run(owner, "keygen", key.path)
        assertEquals(0, made.statusCode, made.output)
        val keys = publicKeys(made.output)
        assertEquals(2, keys.size)
        assertEquals(2, owner.codes.distinct().size)
        assertContains(owner.shown, "nobody can ever update the installed apps again")
        // neither of these goes where a log or an agent can read it
        for (code in owner.codes) assertFalse(code in made.output)
        assertFalse(backup.exists(), "the backup key is never there in plain text")
        assertFalse("PRIVATE KEY" in made.output)
        release(*keys.toTypedArray())
        val before = key.readText()

        // the computer is gone
        assertTrue(key.delete())
        val back = run(Owner(owner.codes[0]), "key", "restore", *at("--to", key.path))
        assertEquals(0, back.statusCode, back.output)
        assertContains(back.output, "A release in overdub/ trusts it")
        assertEquals(before, key.readText())
        assertEquals(keys[0], SigningKey.read(key.toPath()).publicKey)
        val emergency = Owner(owner.codes[1])
        val second = run(emergency, "key", "restore", "--backup-key", *at("--to", backup.path))
        assertEquals(0, second.statusCode, second.output)
        assertEquals(keys[1], SigningKey.read(backup.toPath()).publicKey)
    }

    @Test
    fun `without typing the codes there is no key`() {
        val made = run(Owner(null), "keygen", key.path)
        assertEquals(1, made.statusCode)
        assertContains(made.output, "Nothing was kept")
        assertFalse(key.exists() || copy.exists())
        val none = overdub {
            throw PrintMessage("There is no terminal", 1, true)
        }
            .test(listOf("keygen", key.path))
        assertEquals(1, none.statusCode)
        assertFalse(key.exists() || copy.exists())
        // a typing error, the other code, and one more look at them
        val slow = Owner("1234", "", RecoveryCode.make().text)
        assertEquals(0, run(slow, "keygen", key.path).statusCode)
        assertEquals(5, slow.questions.size)
        assertEquals(1, run(Owner(), "keygen", key.path).statusCode, "it exists")
    }

    @Test
    fun `an app that is out with one key can keep it`() {
        val public = run(Owner(), "keygen", "--one", key.path).output.let(::publicKeys).single()
        release(public)
        val owner = Owner()
        val kept = run(owner, "key", "save", key.path, *at())
        assertEquals(0, kept.statusCode, kept.output)
        assertContains(kept.output, "has no backup key")
        assertContains(owner.shown, "If you lose this computer and the code,")
        assertEquals(1, owner.codes.size)
        assertTrue(key.exists())
        val checked = run(Owner(owner.codes[0]), "key", "check", *at())
        assertEquals(0, checked.statusCode, checked.output)
        assertContains(checked.output, "the key signs")
        assertEquals(1, run(Owner(), "key", "check", "--backup-key", *at()).statusCode)
        // a second copy never replaces the first one
        assertEquals(1, run(Owner(), "key", "save", key.path, *at()).statusCode)
    }

    /** From the Keychain of a Mac, which prints several lines as hexadecimal digits. */
    @Test
    fun `a key can come from standard input`() {
        run(Owner(), "keygen", "--one", key.path)
        val before = System.`in`
        try {
            for (text in
                listOf(key.readText(), key.readText().toByteArray().toHexString() + "\n")) {
                System.setIn(text.byteInputStream())
                val kept = run(Owner(), "key", "save", "-", *at())
                assertEquals(0, kept.statusCode, kept.output)
                assertContains(kept.output, "Nothing here says whether the installed apps trust it")
                assertTrue(copy.delete())
            }
            System.setIn("password".byteInputStream())
            assertContains(run(Owner(), "key", "save", "-", *at()).output, "not a key")
        } finally {
            System.setIn(before)
        }
    }

    @Test
    fun `the release says which key is which`() {
        val public =
            listOf(key, backup).map {
                publicKeys(run(Owner(), "keygen", "--one", it.path).output).single()
            }
        release(*public.toTypedArray())
        for (files in listOf(listOf(backup, key), listOf(backup))) {
            val kept = run(Owner(), "key", "save", *files.map { it.path }.toTypedArray(), *at())
            assertEquals(0, kept.statusCode, kept.output)
            assertContains(kept.output, "still in plain text")
            val claims = KeyFile.read(copy.readText())?.claims
            assertEquals(public[1], claims?.get(KeyFile.BACKUP))
            assertEquals(files.size, claims?.size)
            assertTrue(copy.delete())
        }
        val other = File(dir, "other.key")
        run(Owner(), "keygen", "--one", other.path)
        val refused = run(Owner(), "key", "save", other.path, *at())
        assertEquals(1, refused.statusCode)
        assertContains(refused.output, "would update no app")

        // the release was kept before Overdub recorded its keys
        assertTrue(File(dir, "overdub/1.4.0/keys").delete())
        File(dir, "build.gradle.kts")
            .writeText("overdub { publicKeys = listOf(\"${public[0]}\", \"${public[1]}\") }")
        val said = run(Owner(), "key", "save", backup.path, *at())
        assertContains(said.output, "not checked against the installed app")
        assertEquals(setOf(KeyFile.BACKUP), KeyFile.read(copy.readText())?.claims?.keys)
    }

    @Test
    fun `a wrong code or a changed file is noticed`() {
        val owner = Owner()
        val made = run(owner, "keygen", key.path)
        release(*publicKeys(made.output).toTypedArray())
        val wrong = run(Owner(owner.codes[1]), "key", "check", *at())
        assertEquals(1, wrong.statusCode)
        assertContains(wrong.output, "does not open")
        // a typing error is found before anything is decrypted
        val typed = Owner(owner.codes[0].dropLast(1), owner.codes[0])
        assertEquals(0, run(typed, "key", "check", *at()).statusCode)
        assertContains(typed.questions[1], "typing error")

        val text = copy.readText()
        copy.writeText(text.substringBefore("key 2"))
        val removed = run(Owner(owner.codes[0]), "key", "check", *at())
        assertContains(removed.output, "was changed or removed")
        copy.writeText("<html>")
        assertEquals(1, run(Owner(owner.codes[0]), "key", "check", *at()).statusCode)
        // a test of the backups runs without a person
        copy.writeText(text)
        val file = File(dir, "code").apply { writeText(owner.codes[1] + "\n") }
        val alone = arrayOf("key", "check", "--backup-key", "--code-file", file.path)
        assertEquals(0, run(Owner(null), *alone, *at()).statusCode)
    }

    @Test
    fun `after an emergency the backup key gets one of its own`() {
        val owner = Owner()
        run(owner, "keygen", key.path)
        val restore = arrayOf("key", "restore", "--backup-key")
        run(Owner(owner.codes[1]), *restore, *at("--to", backup.path))
        val old = SigningKey.read(backup.toPath()).publicKey
        val next = File(dir, "next.keys")
        val made = run(Owner(), "key", "next", backup.path, "--file", next.path)
        assertEquals(0, made.statusCode, made.output)
        val keys = publicKeys(made.output)
        assertEquals(old, keys[0])
        assertEquals(mapOf(1 to keys[0], 2 to keys[1]), KeyFile.read(next.readText())?.claims)
        assertFalse("PRIVATE" in made.output)
    }

    @Test
    fun `the public part of a key is the one that Java makes`() {
        repeat(20) {
            val pair = newKeyPair()
            val point = pair.public.encoded.takeLast(SigningKey.POINT).toByteArray()
            val expected = java.util.Base64.getEncoder().encodeToString(point)
            assertEquals(expected, SigningKey(pair.private).publicKey)
        }
    }

    private companion object {
        val CODE = Regex("([0-9A-Z]{4}-){6}[0-9A-Z]{4}")
        val KEY = Regex("[A-Za-z0-9+/]{87}=")
    }
}
