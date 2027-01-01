package at.quickme.overdub.cli

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

internal class KeyCheckTest : KeyProject() {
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
        val trial = SigningKey(newKeyPair().private).publicKey
        kept("1.9.0", keys)
        kept("1.10.0", listOf(trial))
        val wrong = check()
        assertEquals(1, wrong.statusCode, wrong.output)
        assertContains(wrong.output, "overdub/1.10.0/keys")
        File(dir, "build.gradle.kts").writeText("publicKeys = keysOfTheShop")
        for (different in
            listOf(keys.reversed(), listOf(keys.first()), listOf(keys.first(), trial))) {
            kept("1.10.0", different)
            val result = check()
            assertEquals(1, result.statusCode, result.output)
            assertContains(result.output, "overdub/1.10.0/keys")
        }
        // the other way round it was a trial, and another app has versions of its own
        kept("1.10.0", keys)
        kept("1.9.0", listOf(trial))
        kept("1.10.0-rc.1", listOf(trial))
        kept("7.0", keys.reversed(), File(dir, "other"))
        val several = check()
        assertEquals(0, several.statusCode, several.output)
        assertContains(several.output, "other/overdub/7.0/keys")
    }

    @Test
    fun `a newer beta and then the final release take precedence`() {
        val owner = Owner()
        val keys = publicKeys(run(owner, "keygen", key.path).output)
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        for ((old, newer) in
            listOf("1.0-beta.2" to "1.0-beta.10", "1.0-rc.1" to "1.0", "shop-1.4" to "shop-1.5")) {
            kept(old, keys)
            kept(newer, keys.reversed())
            val wrong = check()
            assertEquals(1, wrong.statusCode, wrong.output)
            assertContains(wrong.output, "overdub/$newer/keys")
            kept(old, keys.reversed())
            kept(newer, keys)
            val right = check()
            assertEquals(0, right.statusCode, right.output)
            assertFalse("overdub/$old/keys" in right.output)
        }
        kept("shop-1.5+other", keys.reversed())
        val tied = check()
        assertContains(tied.output, "overdub/shop-1.5+other/keys")
    }

    @Test
    fun `a release that kept no keys cannot borrow them from a previous build`() {
        val owner = Owner()
        val keys = publicKeys(run(owner, "keygen", key.path).output)
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        kept("2", emptyList())
        val dynamic = check()
        assertEquals(0, dynamic.statusCode, dynamic.output)
        assertContains(dynamic.output, "overdub/2/keys")
        val file = File(dir, "build.gradle.kts")
        file.writeText("publicKeys = listOf(\"${keys[0]}\", \"${keys[1]}\")")
        assertEquals(1, check().statusCode)
        file.writeText("publicKeys = keysOfTheShop")
        kept("1", keys)
        val empty = check()
        assertEquals(1, empty.statusCode, empty.output)
        assertContains(empty.output, "overdub/2/keys")
    }

    @Test
    fun `the backup code alone cannot prove a rotation from unrelated keys`() {
        val owner = Owner()
        val (first, second) = publicKeys(run(owner, "keygen", key.path).output)
        File(dir, "build.gradle.kts").writeText("publicKeys = listOf(\"$first\", \"$second\")")
        fun check() = run(Owner(owner.codes[1]), "key", "check", "--backup-key", *at())
        val trial = SigningKey(newKeyPair().private).publicKey
        release(trial)
        val wrong = check()
        assertEquals(1, wrong.statusCode, wrong.output)
        assertFalse("after `key next`" in wrong.output)
        release(trial, first)
        val good = check()
        assertEquals(0, good.statusCode, good.output)
        assertContains(good.output, "after `key next`")
    }

    @Test
    fun `a matching list in the root does not hide a different release in a module`() {
        val owner = Owner()
        val keys = publicKeys(run(owner, "keygen", key.path).output)
        val file = File(dir, "build.gradle.kts")
        file.writeText("publicKeys = listOf(\"${keys[0]}\", \"${keys[1]}\")")
        fun check() = run(Owner(owner.codes[0]), "key", "check", *at())
        kept("2", keys.reversed(), File(dir, "shared"))
        val several = check()
        assertEquals(0, several.statusCode, several.output)
        assertContains(several.output, "shared/overdub/2/keys")
        file.appendText("\npublicKeys = listOf(\"${keys[1]}\")")
        val overwritten = check()
        assertFalse("trusts the same keys" in overwritten.output)
        assertContains(overwritten.output, "build.gradle.kts")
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
}
