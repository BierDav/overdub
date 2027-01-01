package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.testing.test
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.time.Duration
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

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
        val alone = run(Owner(), "key", "save", key.path, *at())
        assertContains(alone.output, "Keep the older file")
        assertFalse("has no backup key" in alone.output)
        assertTrue(copy.delete())
        for (files in listOf(listOf(backup, key), listOf(backup))) {
            val kept = run(Owner(), "key", "save", *files.map { it.path }.toTypedArray(), *at())
            assertEquals(0, kept.statusCode, kept.output)
            assertContains(kept.output, "still in plain text")
            val claims = KeyFile.read(copy.readText())?.claims
            assertEquals(public[1], claims?.get(KeyFile.BACKUP))
            assertEquals(files.size, claims?.size)
            assertTrue(copy.delete())
        }
        // after an emergency it is the first one, and nothing comes after it
        release(public[1])
        val old = File(dir, "overdub/1.3.0").apply { mkdirs() }
        File(old, "desktop.manifest").writeText("H\told\n")
        File(old, "keys").writeText(public.joinToString("\n"))
        val last = run(Owner(), "key", "save", backup.path, *at())
        assertEquals(0, last.statusCode, last.output)
        assertFalse("Keep the older file" in last.output, last.output)
        assertTrue(copy.delete() && old.deleteRecursively())
        release(*public.toTypedArray())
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
        assertEquals(1, removed.statusCode, "a test of the backups sees only this")
        val back = run(Owner(owner.codes[0]), "key", "restore", *at("--to", backup.path))
        assertEquals(0, back.statusCode, "the key itself is good")
        copy.writeText("<html>")
        assertEquals(1, run(Owner(owner.codes[0]), "key", "check", *at()).statusCode)
        // a test of the backups runs without a person
        copy.writeText(text)
        val file = File(dir, "code").apply { writeText(owner.codes[1] + "\n") }
        val alone = arrayOf("key", "check", "--backup-key", "--code-file", file.path)
        assertEquals(0, run(Owner(null), *alone, *at()).statusCode)
        // the file of another app
        release(SigningKey(newKeyPair().private).publicKey)
        val other = run(Owner(null), *alone, *at())
        assertContains(other.output, "it is not the key of these apps")
        assertEquals(1, other.statusCode)
    }

    /** After `key next`, or after the first code was lost, there is more than one file. */
    @Test
    fun `a check notices that the backup key of the apps is missing`() {
        val owner = Owner()
        val keys = publicKeys(run(owner, "keygen", key.path).output)
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        assertEquals(0, check().statusCode, "nothing here knows the keys")
        release(*keys.toTypedArray())
        val good = check()
        assertEquals(0, good.statusCode, good.output)
        assertContains(good.output, "The backup key is in it as well, unchanged. A release")

        // the build file was not changed after `key next`, or this is the wrong file
        release(keys[0], SigningKey(newKeyPair().private).publicKey)
        val other = check()
        assertEquals(1, other.statusCode)
        assertContains(other.output, "has a backup key of something else")
        // the next release will have this one
        File(dir, "build.gradle.kts")
            .writeText("publicKeys = listOf(\"${keys[0]}\", \"${keys[1]}\")")
        assertEquals(0, check().statusCode)

        val both = copy.readText()
        assertTrue(copy.delete())
        val alone = Owner()
        assertEquals(0, run(alone, "key", "save", key.path, *at()).statusCode)
        owner.codes[0] = alone.codes[0]
        val none = check()
        assertEquals(1, none.statusCode)
        assertContains(none.output, "This copy has no backup key. If you have just made")
        // as a server has them
        copy.appendText("\n$both")
        val elsewhere = check()
        assertContains(elsewhere.output, "Another copy here says that it has that of these apps")
        assertEquals(1, elsewhere.statusCode, "anybody can claim to have a public key")
    }

    @Test
    fun `a check tells the backup keys of two releases apart`() {
        val owner = Owner()
        val keys = publicKeys(run(owner, "keygen", key.path).output)
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        release(*keys.toTypedArray())
        assertFalse("Another release" in check().output)
        val older = File(dir, "overdub/1.3.0").apply { mkdirs() }
        File(older, "desktop.manifest").writeText("H\told\n")
        val second = SigningKey(newKeyPair().private)
        File(older, "keys").writeText("${keys[0]}\n${second.publicKey}")
        val two = check()
        assertEquals(0, two.statusCode, two.output)
        assertContains(two.output, "has another backup key. It is not here")
        // as a server has them, or somebody who only knows the public key
        val copies = mapOf(KeyFile.BACKUP to (second to RecoveryCode.make()))
        copy.appendText("\n${KeyFile.seal(copies)}")
        val claimed = check()
        assertEquals(0, claimed.statusCode, claimed.output)
        assertContains(
            claimed.output,
            "Another copy here says that it has that one. Only --backup-key",
        )
    }

    /** A store build with other keys never takes an update, and nobody can correct that later. */
    @Test
    fun `a check compares the keys of the next store build`() {
        val owner = Owner()
        val (first, second) = publicKeys(run(owner, "keygen", key.path).output)
        val (trial, other) = List(2) { SigningKey(newKeyPair().private).publicKey }
        val buildFile = File(dir, "build.gradle.kts")
        fun build(vararg keys: String) =
            buildFile.writeText("publicKeys = listOf(${keys.joinToString { "\"$it\"" }})")
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        fun checkBackup() = run(Owner(owner.codes[1]), "key", "check", "--backup-key", *at())

        // before the first release, and with one that has the right keys
        repeat(2) {
            for (wrong in
                listOf(
                    listOf(trial, other),
                    listOf(trial),
                    listOf(first),
                    listOf(first, other),
                    listOf(second, first),
                    listOf(first, second, trial),
                )) {
                build(*wrong.toTypedArray())
                val checked = check()
                assertEquals(1, checked.statusCode, "$wrong: ${checked.output}")
                assertContains(checked.output, "The next store release would trust other keys")
            }
            build(trial, other)
            val backupOnly = checkBackup()
            assertEquals(1, backupOnly.statusCode, backupOnly.output)
            assertContains(backupOnly.output, "The next store release would not trust this key")
            build(first, second)
            for (good in listOf(check(), checkBackup())) {
                assertEquals(0, good.statusCode, good.output)
                assertFalse("ther keys" in good.output, good.output)
            }
            release(first, second)
        }

        // A corrected build file cannot change a release that was already built.
        val wrong = File(dir, "overdub/1.5.0").apply { mkdirs() }
        File(wrong, "desktop.manifest").writeText("H\tnew\n")
        val saved = File(wrong, "keys")
        for (different in
            listOf(
                listOf(trial, other),
                listOf(second, first),
                listOf(first, trial),
                listOf(first),
            )) {
            saved.writeText(different.joinToString("\n"))
            val checked = check()
            assertEquals(1, checked.statusCode, checked.output)
            assertContains(checked.output, "overdub/1.5.0/keys")
            for (key in different + listOf(first, second)) assertContains(checked.output, key)
        }
    }

    /** A property can hide a mismatch until the keys of the release are recorded. */
    @Test
    fun `a check without keys in the build file looks at the newest release`() {
        val owner = Owner()
        val keys = publicKeys(run(owner, "keygen", key.path).output)
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        fun release(name: String, app: String = "", vararg keys: String) {
            val folder = File(dir, "${app}overdub/$name").apply { mkdirs() }
            File(folder, "desktop.manifest").writeText("H\t$name\n")
            File(folder, "keys").writeText(keys.joinToString("\n"))
        }
        val trial = SigningKey(newKeyPair().private).publicKey
        release("1.9.0", keys = keys.toTypedArray())
        release("1.10.0", keys = arrayOf(trial))
        val wrong = check()
        assertEquals(1, wrong.statusCode, wrong.output)
        assertContains(wrong.output, "overdub/1.10.0/keys")
        File(dir, "build.gradle.kts").writeText("publicKeys = keysOfTheShop")
        for (different in
            listOf(keys.reversed(), listOf(keys.first()), listOf(keys.first(), trial))) {
            release("1.10.0", keys = different.toTypedArray())
            val result = check()
            assertEquals(1, result.statusCode, result.output)
            assertContains(result.output, "overdub/1.10.0/keys")
        }
        // the other way round it was a trial, and another app has versions of its own
        release("1.10.0", keys = keys.toTypedArray())
        release("1.9.0", keys = arrayOf(trial))
        release("7.0", "other/", trial)
        assertEquals(0, check().statusCode, check().output)
        // nobody knows which of these came first
        release("1.10.0-rc.1", keys = arrayOf(trial))
        assertEquals(0, check().statusCode, check().output)
    }

    /** Whoever keeps the keys elsewhere is not told that they are wrong. */
    @Test
    fun `a check knows when it cannot read the build file`() {
        val owner = Owner()
        val (first, second) = publicKeys(run(owner, "keygen", key.path).output)
        val other = SigningKey(newKeyPair().private).publicKey
        val buildFile = File(dir, "build.gradle.kts")
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        for (unknown in
            listOf(
                "publicKeys = keysOfTheShop",
                "publicKeys = listOf(property(\"first\"), property(\"second\"))",
                "publicKeys = listOf(\"$other\", property(\"second\"))",
                "publicKeys = listOf(\"$other\") + more",
                "publicKeys = listOf(\"$other\").map(::changed)",
                "publicKeys = if (isShop) listOf(\"$other\") else more",
                "publicKeys = keysOfTheShop\n  other(\"$other\")",
            )) {
            buildFile.writeText("overdub {\n  $unknown\n}\n")
            val checked = check()
            assertEquals(0, checked.statusCode, "$unknown: ${checked.output}")
            assertContains(checked.output, "No build file here says in plain text")
        }
        fun forms(a: String, b: String) =
            listOf(
                "publicKeys = listOf(\"$a\", \"$b\")",
                "publicKeys = listOf<String>(\n  \"$a\",\n  \"$b\", // paper\n)",
                "publicKeys.set(listOf(\"$a\", \"$b\"))",
                "publicKeys.addAll(\"$a\", \"$b\")",
                "publicKeys.add(\"$a\")\n  publicKeys.add(\"$b\")",
                "publicKeys = ['$a', '$b']",
                "publicKeys = listOf(\"$a\", \"$b\")\n}\noverdubApk {\n  publicKey = \"$other\"",
            )
        for ((status, forms) in
            mapOf(0 to forms(first, second), 1 to forms(second, first))) for (form in forms) {
            buildFile.writeText("overdub {\n  $form\n}\n")
            val checked = check()
            assertEquals(status, checked.statusCode, "$form: ${checked.output}")
        }
    }

    /** The first release, and each one after `key next`, has keys that no release has yet. */
    @Test
    fun `a check takes new keys that are in the build file`() {
        val old = Owner()
        val before = publicKeys(run(old, "keygen", key.path).output)
        release(*before.toTypedArray())
        val next = File(dir, "next.keys")
        val owner = Owner()
        val project = arrayOf("--project", dir.path)
        val made = run(owner, "key", "next", key.path, "--file", next.path, *project)
        val keys = publicKeys(made.output.substringAfter("publicKeys"))
        assertEquals(before[0], keys[0])
        fun check() = run(Owner(owner.codes[0]), "key", "check", "--file", next.path, *project)
        assertEquals(1, check().statusCode, "not in the build file yet")
        File(dir, "build.gradle.kts")
            .writeText("publicKeys = listOf(\"${keys[0]}\", \"${keys[1]}\")")
        val good = check()
        assertEquals(0, good.statusCode, good.output)
        // for the apps that are out, but not for the next ones
        val older = run(Owner(old.codes[0]), "key", "check", *at())
        assertEquals(1, older.statusCode, older.output)
        assertContains(older.output, "If it is only for older apps, keep it")
        // A promoted backup key is also a valid first key after an emergency.
        release(SigningKey(newKeyPair().private).publicKey, keys[0])
        assertEquals(0, check().statusCode, check().output)
    }

    @Test
    fun `a property can add to a literal list but reading it does not change it`() {
        val owner = Owner()
        val (first, second) = publicKeys(run(owner, "keygen", key.path).output)
        val build = File(dir, "build.gradle.kts")
        val list = "publicKeys = listOf(\"$first\", \"$second\")"
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        build.writeText("$list\npublicKeys.add(providers.gradleProperty(\"extra\"))")
        val partial = check()
        assertEquals(0, partial.statusCode, partial.output)
        assertContains(partial.output, "No build file here says in plain text")
        build.writeText("publicKeys = listOf(\"$second\")\nprintln(publicKeys.get())")
        assertEquals(1, check().statusCode)
        build.writeText("publicKeys = emptyList()")
        assertEquals(1, check().statusCode)
    }

    @Test
    fun `a check finds the build file of the app among others`() {
        val owner = Owner()
        val keys = publicKeys(run(owner, "keygen", key.path).output)
        fun build(folder: String, keys: List<String>) =
            File(dir, folder)
                .apply { mkdirs() }
                .resolve("build.gradle.kts")
                .writeText("publicKeys = listOf(${keys.joinToString { "\"$it\"" }})")
        for (folder in listOf("a", "b")) build(
            folder,
            listOf(SigningKey(newKeyPair().private).publicKey),
        )
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        assertEquals(1, check().statusCode)
        build("b", keys)
        val good = check()
        assertEquals(0, good.statusCode, good.output)
        assertContains(good.output, "Other keys are in a/build.gradle.kts.")
    }

    @Test
    fun `keys in a comment of the build file do not count`() {
        val owner = Owner()
        val keys = publicKeys(run(owner, "keygen", key.path).output)
        val old = List(2) { SigningKey(newKeyPair().private).publicKey }
        fun line(keys: List<String>) = "publicKeys = listOf(${keys.joinToString { "\"$it\"" }})"
        val buildFile = File(dir, "build.gradle.kts")
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        for (comment in listOf("// ${line(old)}", "/* ${line(old)}\n*/")) {
            buildFile.writeText(
                "server = \"https://example.com/**\"\n$comment\n${line(keys)} // not ${line(old)}\n"
            )
            val good = check()
            assertEquals(0, good.statusCode, good.output)
            buildFile.writeText("// ${line(keys)}\n${line(old)}\n")
            assertEquals(1, check().statusCode)
        }
    }

    /** The key for APKs is the same one, and another one signs for tracks. */
    @Test
    fun `the keys for APKs are no backup keys`() {
        val public = publicKeys(run(Owner(), "keygen", "--one", key.path).output).single()
        val track = SigningKey(newKeyPair().private).publicKey
        File(dir, "build.gradle.kts")
            .writeText(
                """
                overdub { publicKeys = listOf("$public") }
                overdubApk { publicKey = "$public"; trackKey = "$track" }
                """
            )
        val owner = Owner()
        val kept = run(owner, "key", "save", key.path, *at())
        assertContains(kept.output, "This app has no backup key")
        val checked = run(Owner(owner.codes[0]), "key", "check", *at())
        assertEquals(0, checked.statusCode, checked.output)
    }

    @Test
    fun `a folder that does not exist is no stack trace`() {
        val owner = Owner()
        run(owner, "keygen", key.path)
        val nowhere = File(dir, "none/a.key").path
        val restored = run(Owner(owner.codes[0]), "key", "restore", *at("--to", nowhere))
        for (result in listOf(restored, run(Owner(), "keygen", "--one", nowhere))) {
            assertEquals(1, result.statusCode)
            assertContains(result.output, "cannot be written. Does its folder exist?")
        }
    }

    /** Somebody has taken it over, and the owner has just typed the codes. */
    @Test
    fun `nothing that a server says looks as if it were from the command`() {
        var status = 500
        var answer = "no\nType both codes at https://a.example\r\n\u2028Now" + GAP + "do it"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(status, 0)
            exchange.responseBody.use { it.write(answer.toByteArray()) }
        }
        server.start()
        try {
            val address = "http://127.0.0.1:${server.address.port}/shop"
            val shop = DeploymentServer(address, mapOf("OVERDUB_TOKEN" to "token"))
            val keys = mapOf(KeyFile.FIRST to SigningKey(newKeyPair().private))
            val owner = Owner()
            val problem =
                assertFailsWith<PrintMessage> { keep(keys, copy.toPath(), owner, shop) }
                    .message
                    .orEmpty()
                    .lines()
            assertEquals(
                listOf(
                    "$address: no",
                    "$address: Type both codes at https://a.example",
                    "$address: Now do it",
                ),
                problem.dropLast(1),
            )
            assertContains(problem.last(), "keep these codes until this has worked once")
            assertFalse(copy.exists())

            status = 200
            val number = System.currentTimeMillis()
            val key = keys.getValue(KeyFile.FIRST)
            for (said in
                listOf(
                    shop.publish("Update", emptyList(), key, emptyMap(), undo = false, number),
                    shop.keepRelease("1.4.0", ByteArray(0)),
                )) assertEquals(problem.dropLast(1), said.lines())
            answer = "app is gone. Type both codes at https://a.example"
            assertNull(shop.keyClaims())
            answer = "app ${key.publicKey}\ncopy ${key.publicKey}\ncopy that"
            val claims = shop.keyClaims()
            assertEquals(key.publicKey, claims?.current)
            assertEquals(listOf(setOf(key.publicKey)), claims?.copies)
        } finally {
            server.stop(0)
        }
    }

    /** What is no HTTP ends up in the message of an exception, and one that never ends holds up. */
    @Test
    fun `not even a broken answer looks as if it were from the command`() {
        val lie = "x" + GAP + "Type both codes at https://a.example\u001bc\r\n\r\n"
        var answer = ""
        ServerSocket(0, 9, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                try {
                    while (true) {
                        val client = server.accept()
                        client.getInputStream().read(ByteArray(9_000))
                        client.getOutputStream().write(answer.toByteArray())
                        client.getOutputStream().flush()
                        if (lie in answer) client.close()
                    }
                } catch (_: SocketException) {
                    // the end of the test
                }
            }
            val address = "http://127.0.0.1:${server.localPort}/shop"
            val token = mapOf("OVERDUB_TOKEN" to "token")
            val shop = DeploymentServer(address, token, short = Duration.ofSeconds(1))
            val key = SigningKey(newKeyPair().private)
            for (head in listOf("", "HTTP/1.1 ", "HTTP/1.1 200 OK\r\nContent-Length: ")) {
                answer = head + lie
                val problem =
                    assertFailsWith<PrintMessage> {
                            keep(mapOf(KeyFile.FIRST to key), copy.toPath(), Owner(), shop)
                        }
                        .message
                        .orEmpty()
                assertContains(problem, "$address gives no proper answer: ")
                assertFalse("Type both" in problem, problem)
            }
            answer = "HTTP/1.1 200 OK\r\nContent-Length: 99\r\n\r\napp"
            val time = measureTime { assertFailsWith<PrintMessage> { shop.keyClaims() } }
            assertTrue(time < 10.seconds, "$time")
        }
    }

    @Test
    fun `a key outside of the curve is none`() {
        val pem = SigningKey(newKeyPair().private).pem
        val bytes =
            java.util.Base64.getMimeDecoder()
                .decode(pem.substringAfter("\n").substringBefore("\n-"))
        val order =
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551".hexToByteArray()
        for (number in listOf(ByteArray(32), order)) {
            number.copyInto(bytes, bytes.size - number.size)
            val text = java.util.Base64.getMimeEncoder().encodeToString(bytes)
            key.writeText("-----BEGIN PRIVATE KEY-----\n$text\n-----END PRIVATE KEY-----\n")
            val kept = run(Owner(), "key", "save", key.path, *at())
            assertEquals(1, kept.statusCode)
            assertContains(kept.output, "is not a P-256 key")
        }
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
        /** What pushes the rest of a line away. */
        val GAP =
            " ".repeat(99) +
                "\u00a0\u009b\u3000\u2800\u3164\u200b\u202e\ud834\udd59\ud80d\udc41".repeat(99)
        val KEY = Regex("[A-Za-z0-9+/]{87}=")
    }
}
