package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.testing.test
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** Codes that go into stores of the owner, so that nobody sees them. */
class KeyCodesTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-codes").toFile()
    private val key = File(dir, "overdub.key")
    private val copy = File(dir, "overdub.keys")
    private val first = File(dir, "first")
    private val second = File(dir, "second")

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private val noTerminal = { throw PrintMessage("There is no terminal", 1, true) }

    private fun run(vararg arguments: String) = overdub(noTerminal).test(arguments.toList())

    /** Like a good store: it replaces nothing. */
    private fun storing(file: File) = "set -C; cat > '$file'"

    private fun code(file: File, store: String = storing(file), read: String = "cat '$file'") =
        arrayOf("--store-code", store, "--read-code", read)

    private fun backup(file: File, store: String = storing(file), read: String = "cat '$file'") =
        arrayOf("--store-backup-code", store, "--read-backup-code", read)

    private fun at(vararg more: String) = arrayOf("--file", copy.path, "--project", dir.path, *more)

    @Test
    fun `two stores keep the codes without a terminal`() {
        val made = run("keygen", key.path, *code(first), *backup(second))
        assertEquals(0, made.statusCode, made.output)
        val codes = listOf(first, second).map { it.readText().trim() }
        assertEquals(2, codes.mapNotNull(RecoveryCode::read).distinctBy { it.text }.size)
        for (code in codes) assertFalse(code in made.output)
        assertContains(made.output, "the key that signs every update is where --store-code has put")
        assertContains(made.output, "the backup key is where --store-backup-code has put it")
        assertContains(made.output, "nobody can ever update the installed apps again")
        assertContains(made.output, "can get both codes")

        val read = arrayOf("--read-code", "cat '$first'")
        val checked = run("key", "check", *read, *at())
        assertEquals(0, checked.statusCode, checked.output)
        assertContains(checked.output, "Do that with --backup-key")
        val before = key.readText()
        assertTrue(key.delete())
        assertEquals(0, run("key", "restore", *read, *at("--to", key.path)).statusCode)
        assertEquals(before, key.readText())
        val other = arrayOf("--backup-key", "--read-code", "cat '$second'")
        assertEquals(0, run("key", "check", *other, *at()).statusCode)
        // the code of the other key
        assertEquals(1, run("key", "check", "--backup-key", *read, *at()).statusCode)

        val next = File(dir, "next.keys")
        val codes2 = code(File(dir, "3")) + backup(File(dir, "4"))
        val kept = run("key", "next", key.path, "--file", next.path, *codes2)
        assertEquals(0, kept.statusCode, kept.output)
        assertEquals(2, KeyFile.read(next.readText())?.claims?.size)
    }

    /** As `overdub` is started, by something that is no person. */
    @Test
    fun `no code is where somebody else could see it`() {
        // All that others can see while a command runs. It prints the code wherever it can.
        fun loud(file: File) =
            "ps -A -o args; env; code=\$(cat); ps -A -o args; env"
                .let {
                    "{ $it; } >> '$dir/seen'; echo \"\$code\"; echo \"\$code\" >&2; echo \"\$code\" > '$file'"
                }
        val arguments =
            code(
                first,
                loud(first),
                "ps -A -o args >> '$dir/seen'; cat '$first' | tee /dev/stderr",
            ) + backup(second, loud(second), "cat '$second'; cat '$second' >&2")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val program = listOf(java, "-cp", System.getProperty("java.class.path"), MAIN)
        fun start(vararg more: String): Pair<Int, String> {
            val process =
                ProcessBuilder(program + more).redirectErrorStream(true).directory(dir).start()
            process.outputStream.close()
            val output = process.inputStream.readBytes().decodeToString()
            assertTrue(process.waitFor(9, TimeUnit.SECONDS))
            return process.exitValue() to output
        }
        val (exit, output) = start("keygen", key.path, *arguments)
        assertEquals(0, exit, output)
        // and if it fails
        val (bad, problem) =
            start("key", "check", "--read-code", "echo no; cat '$first'; cat '$first' >&2")
        assertEquals(1, bad, problem)
        assertContains(problem, "printed no recovery code")
        val seen = File(dir, "seen").readText()
        assertContains(seen, MAIN)
        for (file in listOf(first, second)) {
            val code = file.readText().trim()
            val isCode = RecoveryCode.read(code) != null
            assertTrue(isCode)
            for (text in listOf(output, problem, seen, copy.readText())) assertFalse(code in text)
            // and in no other file
            val files = dir.walk().filter { it.isFile && code in it.readText() }.toList()
            assertEquals(listOf(file), files)
        }
    }

    @Test
    fun `only a code that comes back counts`() {
        val lost = File(dir, "lost")
        val wrong = RecoveryCode.make().text
        for ((arguments, message) in
            listOf(
                // forgets it, or never wanted it
                code(first, "cat > /dev/null") + backup(second) to "--read-code failed",
                code(first, "true") + backup(second) to "--read-code failed",
                code(first, "exit 3") + backup(second) to "--store-code failed",
                code(first) + backup(second, "cat > '$second'; exit 1") to
                    "--store-backup-code failed",
                code(first, read = "cat '$first' && echo and more") + backup(second) to
                    "printed no recovery code",
                code(first, read = "test -e '$first' && echo $wrong") + backup(second) to
                    "but another",
                // the second one takes the place of the first
                code(first, "cat > '$lost'", "cat '$lost'") +
                    backup(second, "cat >'$lost'", "cat  '$lost'") to "but another",
            )) {
            val made = run("keygen", key.path, *arguments)
            assertEquals(1, made.statusCode, made.output)
            assertContains(made.output, message)
            assertContains(made.output, "Nothing was kept, so the codes of this try open nothing")
            assertContains(made.output, "may be where --store-code puts it")
            assertFalse(key.exists() || copy.exists(), message)
            for (file in listOf(first, second, lost)) file.delete()
        }
        // no such folder
        val nowhere = File(dir, "none/overdub.keys").path
        val unwritten = run("key", "save", newKey(), "--file", nowhere, *code(first))
        assertEquals(1, unwritten.statusCode)
        assertContains(unwritten.output, "may be where --store-code puts it")
        assertTrue(first.delete())
        // The server may have the file, so these codes may still open something.
        val made =
            run("key", "save", newKey(), *at("--server", "http://127.0.0.1:1/shop"), *code(first))
        assertEquals(1, made.statusCode, made.output)
        assertFalse(copy.exists())
        assertContains(made.output, "keep these codes until this has worked once")
        assertContains(made.output, "is where --store-code has put it")
        assertFalse(first.readText().trim() in made.output)
    }

    private fun newKey(): String {
        if (!key.exists()) assertEquals(0, run("keygen", "--one", key.path).statusCode)
        return key.path
    }

    /** It could be the only code of an older file. */
    @Test
    fun `a store that has something already is left alone`() {
        for (there in listOf("${RecoveryCode.make().text}\n", "a password")) {
            second.writeText(there)
            val overwriting = backup(second, "cat > '$second'")
            val made = run("keygen", key.path, *code(first), *overwriting)
            assertEquals(1, made.statusCode, made.output)
            assertContains(made.output, "There is something already where --store-backup-code")
            assertEquals(there, second.readText())
            assertFalse(first.exists() || key.exists() || copy.exists())
            assertFalse(there.trim() in made.output)
        }
    }

    @Test
    fun `options that keep no code safe are refused`() {
        val path = newKey()
        for ((arguments, message) in
            listOf(
                arrayOf("--store-code", "cat") to "belong together",
                arrayOf("--read-backup-code", "cat") to "belong together",
                code(first) + backup(second, storing(first)) to "the same place",
                code(first) + backup(second, read = " cat '$first'") to "the same place",
                // it has only one key
                code(first) + backup(second) to "has nothing to keep",
            )) {
            val kept = run("key", "save", path, *at(), *arguments)
            assertEquals(1, kept.statusCode, kept.output)
            assertContains(kept.output, message)
            assertFalse(first.exists() || second.exists() || copy.exists())
        }
        val one = run("keygen", "--one", File(dir, "one").path, *code(first))
        assertContains(one.output, "--one makes no code")
        assertEquals(1, one.statusCode)
        // without one of them, its code still needs a terminal
        val half = run("keygen", File(dir, "half").path, *code(first))
        assertContains(half.output, "There is no terminal")
        assertFalse(first.exists())
        assertContains(run("key", "save", path, *at()).output, "There is no terminal")
    }

    @Test
    fun `the terminal shows only the code without a store`() {
        var shown = ""
        val paper =
            object : Terminal {
                override fun show(text: String) {
                    shown = text
                }

                override fun ask(question: String): String {
                    assertContains(question, "backup")
                    assertFalse(first.exists(), "nothing is stored before somebody has the other")
                    return shown.lines().single { RecoveryCode.read(it) != null }
                }
            }
        val made = overdub { paper }.test(listOf("keygen", key.path, *code(first)))
        assertEquals(0, made.statusCode, made.output)
        assertContains(shown, "both codes")
        assertFalse(first.readText().trim() in shown)
        assertFalse("can get both codes" in made.output)
    }

    @Test
    fun `a command that waits for an answer does not hold up forever`() {
        val code = RecoveryCode.make()
        val time = measureTime {
            for (command in listOf("sleep 60", "sleep 60 & echo started")) assertFailsWith<
                PrintMessage
            > {
                CodeSource("--read-code", command, 1.seconds).read()
            }
            val store = CodeStore("--store-code", "sleep 60", CodeSource("", ""), 1.seconds)
            assertFailsWith<PrintMessage> { store.put(code) }
        }
        assertTrue(time < 20.seconds, "$time")
    }

    /**
     * What the README says for a Mac. There it is the real Keychain, in a file of its own.
     * Elsewhere a program stands in for `security` that reads its commands in the same way.
     */
    @Test
    fun `the commands for the Keychain show the code to nobody`() {
        val readme =
            generateSequence(File("").absoluteFile) { it.parentFile }
                .map { File(it, "README.md") }
                .first { it.exists() && "## The two keys" in it.readText() }
                .readText()
        fun command(option: String) =
            Regex("^ +$option '(.+)'( \\\\)?$", RegexOption.MULTILINE)
                .findAll(readme)
                .single()
                .groupValues[1]
        val isMac = System.getProperty("os.name").startsWith("Mac")
        val keychain = File(dir, "test.keychain-db").path
        if (isMac) {
            security("create-keychain", "-p", "test", keychain)
            security("unlock-keychain", "-p", "test", keychain)
        }
        val said = File(dir, "said")
        File(dir, "security").apply {
            writeText(if (isMac) realSecurity(said, keychain) else falseSecurity(said))
            setExecutable(true)
        }
        try {
            val path = "PATH='$dir':\"\$PATH\"; "
            val store = path + command("--store-code")
            val read = path + command("--read-code")
            val arguments = arrayOf("--store-code", store, "--read-code", read)
            val kept = run("key", "save", newKey(), *at(), *arguments)
            assertEquals(0, kept.statusCode, kept.output)
            assertEquals(0, run("key", "check", "--read-code", read, *at()).statusCode)
            val code = CodeSource("", read).read().text
            assertContains(said.readText(), "-i")
            assertFalse(code in said.readText())
            // the command itself replaces nothing, for a store that was locked at first
            val other = CodeStore("--store-code", store, CodeSource("", read))
            assertFailsWith<PrintMessage> { other.put(RecoveryCode.make()) }
            assertEquals(code, CodeSource("", read).read().text)
        } finally {
            if (isMac) security("delete-keychain", keychain)
        }
    }

    private fun security(vararg arguments: String) {
        val process = ProcessBuilder("/usr/bin/security", *arguments).inheritIO().start()
        assertEquals(0, process.waitFor(), arguments.first())
    }

    private fun realSecurity(said: File, keychain: String) =
        """
        #!/bin/sh
        echo "$@" >> '$said'
        if [ "$1" = -i ]; then
          while read -r line; do echo "${'$'}line $keychain"; done | /usr/bin/security -i
        else
          exec /usr/bin/security "$@" '$keychain'
        fi
        """
            .trimIndent()

    private fun falseSecurity(said: File) =
        """
        #!/bin/sh
        echo "$@" >> '$said'
        item='$dir/item'
        if [ "$1" = -i ]; then
          read -r line
          set -- ${'$'}line
          [ "$1 $2 $4 $6" = "add-generic-password -a -s -w" ] || exit 2
          [ -e "${'$'}item" ] && exit 45
          echo "$7" > "${'$'}item"
        else
          [ "$1 $2 $4 $6" = "find-generic-password -a -s -w" ] || exit 2
          [ -e "${'$'}item" ] || exit 44
          cat "${'$'}item"
        fi
        """
            .trimIndent()

    private companion object {
        const val MAIN = "at.quickme.overdub.cli.MainKt"
    }
}
