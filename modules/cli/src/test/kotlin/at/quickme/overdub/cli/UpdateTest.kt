package at.quickme.overdub.cli

import at.quickme.overdub.Overdub
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `overdub update` with a script instead of Gradle. The tests of the plugin use a real one. */
class UpdateTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-update").toFile()
    private val updates = File(dir, "shared/build/overdub/updates")
    private val summary = File(dir, "summary.md")

    init {
        // copies what a test has prepared for a release to where the plugin puts it
        write(
            "gradlew",
            """
            #!/bin/sh
            echo "${'$'}*" >> calls.txt
            for a in "${'$'}@"; do case "${'$'}a" in -Poverdub.release=*) release="${'$'}{a#*=}" ;; esac; done
            mkdir -p shared/build/overdub/patch
            cp -R "gradle/${'$'}release/." shared/build/overdub/patch/
            if [ -f "gradle/${'$'}release.log" ]; then cat "gradle/${'$'}release.log"; exit 1; fi
            """
                .trimIndent()
                .toByteArray(),
        )
        File(dir, "gradlew").setExecutable(true)
    }

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun write(path: String, content: ByteArray) =
        File(dir, path).also { it.parentFile.mkdirs() }.writeBytes(content)

    /** Keeps a release and prepares what Gradle builds for it. */
    private fun release(
        name: String,
        target: String,
        file: String = "",
        content: ByteArray? = null,
    ) {
        write("shared/overdub/$name/$target.manifest", byteArrayOf())
        File(dir, "gradle/$name").mkdirs()
        if (content == null) return
        write("gradle/$name/$target/$file", content)
        write("gradle/$name/$target/report.txt", "changed 1".toByteArray())
    }

    private fun run(vararg arguments: String): CliktCommandTestResult =
        overdub()
            .test(
                listOf("update", "--project", dir.path) + arguments,
                envvars = mapOf("GITHUB_STEP_SUMMARY" to summary.path),
            )

    @Test
    fun `a warning is below its update`() {
        release("1", "desktop", "update.ovd", UPDATE)
        val warning = "warning: App.kt:4: the reference to onEvent is not equal"
        val report =
            "changed 1\n  note: only in the report\n  $warning\nmodule a: changed 1\n  $warning\n"
        write("gradle/1/desktop/report.txt", report.toByteArray())
        val result = run()
        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, "files\n    $warning\n\n")
        assertFalse("only in the report" in result.stdout, result.stdout)
        assertContains(summary.readText(), "App&#46;kt&#58;4")
    }

    @Test
    fun `publish uses only unchanged outputs of a completed update`() {
        val key = File(dir, "test.key")
        val site = File(dir, "site")
        overdub().test(listOf("keygen", "--one", key.path))
        fun publish() =
            overdub()
                .test(
                    listOf("publish", "--project", dir.path, "--key", key.path, "--to", site.path)
                )
        release("1", "desktop", "update.ovd", UPDATE)
        val completed = run()
        assertEquals(0, completed.statusCode)
        assertContains(completed.stdout, "overdub publish --project '$dir'")
        File(updates, "1/stale.ovd").writeBytes(Overdub.nothing("stale"))
        val sent = publish()
        assertEquals(0, sent.statusCode, sent.output)
        assertEquals(listOf("host"), site.list()?.toList())
        File(updates, "1/desktop.ovd").writeBytes(Overdub.nothing("other"))
        assertTrue(publish().statusCode != 0)
        assertFalse(File(site, "other").exists())

        assertEquals(0, run("--check").statusCode)
        assertTrue(publish().statusCode != 0)
        assertEquals(0, run().statusCode)
        release("2", "desktop", "refused.txt", "no entry".toByteArray())
        assertEquals(1, run().statusCode)
        assertTrue(publish().statusCode != 0)
    }

    @Test
    fun `a release that only a live preview needed gets no update`() {
        release("1", "desktop", "update.ovd", UPDATE)
        release("2", "desktop", "refused.txt", "no entry".toByteArray())
        write("shared/overdub/2/.gitignore", "*".toByteArray())
        val result = run()
        assertEquals(0, result.statusCode, result.output)
        assertFalse("overdub.release=2" in File(dir, "calls.txt").readText())
        assertContains(result.output, "live previews: 2")
        assertEquals(1, run("--release", "2").statusCode, "unless somebody asks for it")

        // a merge brings the same release, and leaves the mark
        fun git(vararg words: String) =
            assertEquals(0, ProcessBuilder("git", *words).directory(dir).start().waitFor())
        git("init", "--quiet")
        git("add", "--force", "shared/overdub/2/desktop.manifest")
        assertEquals(1, run().statusCode)
    }

    /** Overdub does not compare them, so it must not say that nothing changed. */
    @Test
    fun `files that only a store build can contain are named`() {
        fun git(vararg words: String) {
            val name =
                arrayOf("-c", "user.name=a", "-c", "user.email=a", "-c", "commit.gpgsign=false")
            val process = ProcessBuilder("git", *name, *words).directory(dir).start()
            assertEquals(0, process.waitFor(), process.errorStream.bufferedReader().readText())
        }
        fun commit() = git("add", ".").also { git("commit", "--quiet", "--message", "a") }
        val ios =
            listOf("iosApp/iosApp/Info.plist", "iosApp/iosApp/Wrap \"Ü\".swift", "iosApp/font.ttf")
        val android = "androidApp/src/main/AndroidManifest.xml"
        for (path in ios + "iosApp/app.xcodeproj/project.pbxproj" + "shared/App.kt") write(
            path,
            "a".toByteArray(),
        )
        write(android, "android.intent.action.MAIN".toByteArray())
        write("build.gradle.kts", "withId(\"com.android.application\") {}".toByteArray())
        write("androidApp/build.gradle.kts", "alias(libs.plugins.agp.app)".toByteArray())
        fun release(name: String, target: String) =
            release(name, target, "update.ovd", Overdub.nothing(name + target))
        release("1", "iosArm64")
        val note = "Not in any update"
        assertContains(
            run("--check").output,
            "could not check what changed in the Xcode project, because Git",
        )
        git("init", "--quiet")
        run("--check").output.let {
            assertFalse(note in it, it)
            assertContains(it, "because Git does not have the commit of 1")
        }
        commit()
        assertFalse(note in run("--check").output, "nothing has changed")
        write("shared/App.kt", "b".toByteArray())
        assertFalse(note in run("--check").output, "Overdub compares this one")

        for (path in ios) write(path, "b".toByteArray())
        fun since(releases: String, files: List<String>) =
            "Changed since $releases: ${files.sorted().joinToString()}\n"
        assertContains(run("--check").output, since("1", ios))
        assertContains(summary.readText(), "Info&#46;plist")
        commit()
        // Another computer builds this one, later than the first.
        release("1", "android")
        commit()
        assertContains(run("--check").output, since("1", ios))
        write(android, "android.intent.action.MAIN b".toByteArray())
        assertContains(run("--check").output, since("1", ios + android))

        git("mv", "iosApp/font.ttf", "font.ttf")
        commit()
        assertContains(run("--check").output, since("1", ios + android))
        release("2", "android")
        release("3", "android")
        commit()
        write("androidApp/src/test/Test.kt", "b".toByteArray())
        run("--check").output.let { assertFalse("Changed since 2" in it, it) }
        write("androidApp/New\n.kt", "b".toByteArray())
        assertContains(run("--check").output, since("2, 3", listOf("androidApp/New?.kt")))

        val head = ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start()
        write(".git/shallow", head.inputStream.readBytes())
        assertContains(run("--check").output, "set fetch-depth: 0")
        assertContains(run("--check", "--store-file", "ios").output, "'ios' fits no file in Git")
    }

    @Test
    fun `the source of a generated Xcode project and own files are named, too`() {
        fun git(vararg words: String): String {
            val name =
                arrayOf("-c", "user.name=a", "-c", "user.email=a", "-c", "commit.gpgsign=false")
            val process = ProcessBuilder("git", *name, *words).directory(dir).start()
            val text = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), process.errorStream.bufferedReader().readText())
            return text.trim()
        }
        fun commit() = git("add", ".").also { git("commit", "--quiet", "--message", "a") }
        write("ios/project.yml", "name: App\ntargets:\n  App:\n".toByteArray())
        write("docs/project.yml", "pages: 1\n".toByteArray())
        write("ios/App/logo.png", "a".toByteArray())
        write("gradle.properties", "a=1".toByteArray())
        git("init", "--quiet")
        commit()
        release("1", "iosArm64", "update.ovd", Overdub.nothing("1"))
        write("shared/overdub/1/iosArm64.commit", (git("rev-parse", "HEAD") + "\n").toByteArray())
        write("ios/project.yml", "name: App\ntargets:\n  Other:\n".toByteArray())
        write("docs/project.yml", "pages: 2\n".toByteArray())
        commit() // with the files of the release, after the store build

        val note = "Changed since 1: "
        assertContains(run("--check").output, note + "ios/project.yml\n")
        assertEquals(0, run("--check").statusCode)
        assertEquals(1, run("--check", "--fail-on-store-files").statusCode)
        write("ios/App/logo.png", "b".toByteArray())
        write("gradle.properties", "a=2".toByteArray())
        assertContains(run("--check").output, note + "ios/App/logo.png, ios/project.yml\n")
        assertContains(
            run("--check", "--store-file", "*.properties").output,
            note + "gradle.properties, ios/App/logo.png, ios/project.yml\n",
        )
        for (pattern in listOf("**/gradle.properties", "gradle.{properties,xml}")) assertContains(
            run("--check", "--store-file", pattern).output,
            note + "gradle.properties, ",
        )
        // A pattern with a mistake in it would never say anything.
        for (pattern in listOf("ios", "./gradle.properties", "/ios/**", "gradel.properties")) {
            val all = arrayOf("--check", "--fail-on-store-files", "--store-file", pattern)
            assertContains(run(*all).output, "--store-file '$pattern' fits no file in Git")
        }
        assertContains(run("--store-file", "[").output, "--store-file '[' is no pattern")
        // Not the source of an Xcode project, also if it is gone.
        val docs = File(dir, "docs/project.yml")
        docs.delete()
        assertFalse("docs/project.yml" in run("--check").output)
        write("docs/project.yml", "pages: 2\n".toByteArray())

        // A squash has lost the commit: then the one with the files of the release has to do.
        write("shared/overdub/1/iosArm64.commit", ("0".repeat(40) + "\n").toByteArray())
        commit()
        run("--check").output.let {
            assertContains(it, "does not have the commit of the store build of 1")
            assertContains(it, note + "ios/App/logo.png\n")
        }
        assertEquals(1, run("--check", "--fail-on-store-files").statusCode)
        write("shared/overdub/1/iosArm64.commit", (git("rev-parse", "HEAD") + "\n").toByteArray())
        fun checked() = run("--check", "--fail-on-store-files")
        assertFalse(note in checked().output)
        assertEquals(0, checked().statusCode)

        // Refused code is an answer of the check and no error, but a store file still is one.
        release("1", "iosArm64", "refused.txt", "App.kt:3: no entry\n".toByteArray())
        assertContains(checked().output, "no entry")
        assertEquals(0, checked().statusCode)
        write("ios/App/logo.png", "c".toByteArray())
        assertEquals(1, checked().statusCode)
    }

    @Test
    fun `a build inside of the app uses the wrapper of the app`() {
        File(dir, ".git").mkdirs()
        val part = File(dir, "part").apply { mkdirs() }
        File(dir, "gradlew").writeText("#!/bin/sh\npwd > where.txt\n")
        assertEquals(0, startGradle(part.canonicalFile, emptyList()).waitFor())
        assertEquals(part.canonicalPath, File(part, "where.txt").readText().trim())
    }

    @Test
    fun `release shows the public keys kept by this build in order`() {
        val keys = List(2) { SigningKey(newKeyPair().private).publicKey }
        val folder = File(dir, "shared/overdub/1.4.0")
        write("shared/overdub/1.4.0/desktop.manifest", "H\thost\n".toByteArray())
        write("shared/overdub/1.4.0/keys", keys.joinToString("\n").toByteArray())
        val wrapper = File(dir, "gradlew")
        val line = "Overdub: keep ${folder.canonicalPath} in Git, updates of 1.4.0 need it"
        wrapper.writeText("#!/bin/sh\necho '$line'\necho '$line'\n")
        fun invoke() = overdub().test(listOf("release", "--project", dir.path))
        val result = invoke()
        assertEquals(0, result.statusCode, result.output)
        assertContains(result.output, keys.joinToString(", "))
        assertEquals(1, result.output.split("overdub key check").size - 1)
        File(folder, "keys").writeText("")
        assertContains(invoke().output, "recorded no public keys")
        wrapper.appendText("exit 1\n")
        assertFalse("overdub key check" in invoke().output)
    }

    @Test
    fun `release uses the project wrapper and reports a failed build`() {
        val wrapper = File(dir, "gradlew")
        fun invoke() = overdub().test(listOf("release", "--project", dir.path))
        wrapper.writeText("#!/bin/sh\necho \$@\n")
        val result = invoke()
        assertEquals(0, result.statusCode, result.output)
        assertContains(result.output, "overdubRelease")
        wrapper.appendText("exit 1\n")
        assertTrue(invoke().statusCode != 0)
    }

    @Test
    fun `every release has a row, and only updates are collected`() {
        release("1.2.0", "desktop", "refused.txt", "App.kt:3: no entry\n".toByteArray())
        release("1.3.0", "desktop", "update.ovd", Overdub.nothing("other"))
        release("1.4.0", "desktop", "update.ovd", UPDATE)
        release("1.4.0", "iosArm64")
        // of the last build on this computer, not a release
        write("shared/build/overdub/installed/desktop.manifest", byteArrayOf())

        val result = run()
        assertContains(
            result.stdout,
            """
            release  target           result
            1.2.0    shared desktop   needs a store release
                App.kt:3: no entry
            1.3.0    shared desktop   nothing changed
            1.4.0    shared desktop   update, 1 KB, 1 function, 2 files
            1.4.0    shared iosArm64  not built, not possible here or no longer a target

            This can go out as an update for some apps. The others need a store release. Not every target was built.
            """
                .trimIndent(),
        )
        assertEquals(1, result.statusCode, "nobody may publish half of a rollout by accident")
        assertEquals(0, run("--check").statusCode)
        assertEquals(
            setOf("1.2.0/desktop.txt", "1.4.0/desktop.ovd", "1.4.0/desktop.txt"),
            updates.walk().filter { it.isFile }.map { it.relativeTo(updates).path }.toSet(),
        )
        assertContentEquals(UPDATE, File(updates, "1.4.0/desktop.ovd").readBytes())
    }

    @Test
    fun `only the releases that were asked for`() {
        release("1.3.0", "desktop", "update.ovd", Overdub.nothing("other"))
        release("1.4.0", "desktop", "update.ovd", UPDATE)
        release("1.4.0", "android", "update.ovd", Overdub.nothing("android"))
        assertEquals(0, run("--release", "1.4.0").statusCode)
        assertEquals(
            ":shared:overdubUpdate -Poverdub.mode=patch -Poverdub.release=1.4.0 " +
                "-Poverdub.refused=ok --continue --console=plain",
            File(dir, "calls.txt").readText().trim(),
        )
        val unknown = run("--release", "2.0.0")
        assertEquals(1, unknown.statusCode)
        assertContains(unknown.output, "there is no release 2.0.0, only 1.3.0, 1.4.0")
    }

    /** An older command line tool or CI job can have built one target of a release. */
    @Test
    fun `each run asks the version that built the release`() {
        for ((target, version) in
            listOf("android" to "0.9", "desktop" to "1.0", "iosArm64" to "0.9")) {
            release("1.4.0", target, "update.ovd", Overdub.nothing(target))
            write(
                "shared/overdub/1.4.0/$target.manifest",
                "H\tx\nV\tkotlin 2.5.0\toverdub $version\n".toByteArray(),
            )
        }
        assertEquals(0, run().statusCode)
        val rest = "-Poverdub.mode=patch -Poverdub.release=1.4.0"
        assertEquals(
            listOf(
                ":shared:overdubUpdate -x :shared:overdubUpdateDesktop $rest -Poverdub.built=0.9",
                ":shared:overdubUpdate -x :shared:overdubUpdateAndroid -x :shared:overdubUpdateIosArm64 $rest -Poverdub.built=1.0",
            ),
            File(dir, "calls.txt").readLines().map { it.substringBefore(" -Poverdub.refused") },
        )
    }

    /** Gradle still has to know which app the module is for. */
    @Test
    fun `apps of two versions share a module`() {
        val versions = listOf("one" to "0.9", "two" to "1.0")
        for ((app, version) in versions) {
            val head = "H\tx\nV\tkotlin 2.5.0\toverdub $version\n"
            write("$app/overdub/1.4.0/desktop.manifest", head.toByteArray())
            write("$app/overdub/1.4.0/core/desktop.manifest", PART)
        }
        File(dir, "gradle/1.4.0").mkdirs()
        run("--check")
        val rest = "-Poverdub.mode=patch -Poverdub.release=1.4.0"
        assertEquals(
            versions.map { (app, version) ->
                ":$app:overdubUpdate $rest -Poverdub.app=:$app -Poverdub.built=$version"
            },
            File(dir, "calls.txt").readLines().map { it.substringBefore(" -Poverdub.refused") },
        )
    }

    /** Gradle builds a module against the release of one app at a time. */
    @Test
    fun `only apps that share a module need a run each`() {
        fun calls(): List<String> {
            val file = File(dir, "calls.txt").also { it.delete() }
            run("--check")
            return file.readLines().map { it.substringBefore(" --continue") }
        }
        val rest = "-Poverdub.mode=patch -Poverdub.release=1.4.0"
        for (app in listOf("one", "two")) {
            write("$app/overdub/1.4.0/desktop.manifest", byteArrayOf())
            write("$app/overdub/1.4.0/android.manifest", byteArrayOf())
            write("$app/overdub/1.4.0/of/$app/desktop.manifest", PART)
        }
        File(dir, "gradle/1.4.0").mkdirs()
        val together = ":one:overdubUpdate :two:overdubUpdate $rest -Poverdub.refused=ok"
        assertEquals(listOf(together), calls())

        for (app in listOf("one", "two")) write(
            "$app/overdub/1.4.0/feature/core/desktop.manifest",
            PART,
        )
        assertEquals(
            listOf("one", "two").map {
                ":$it:overdubUpdate $rest -Poverdub.app=:$it -Poverdub.refused=ok"
            },
            calls(),
        )
    }

    private fun archive(family: String, id: String) {
        val source = Overdub.nothing(family)
        val index = "OVU2 $family $id\n${hash(source)} ${source.size}\n\n".encodeToByteArray()
        release("1", "desktop", "update.ovd", index + source)
    }

    private fun hash(bytes: ByteArray) =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    @Test
    fun `a preview selects the archive even when the reference app has no changes`() {
        val family = "u0123456789abcdef"
        archive(family, "0011223344556677")
        assertEquals(0, run().statusCode)
        val key = File(dir, "test.key")
        val site = File(dir, "preview")
        overdub().test(listOf("keygen", "--one", key.path))
        val publish = listOf("publish", "--project", dir.path, "--key", key.path, "--to", site.path)
        assertTrue(overdub().test(publish).statusCode != 0)
        val result = overdub().test(publish + "--preview")
        assertEquals(0, result.statusCode, result.output)
        assertTrue(File(site, "$family/latest").isFile)
    }

    @Test
    fun `a linked app still shares a module with the one that has to compile`() {
        val family = "u0123456789abcdef"
        val id = "0011223344556677"
        archive(family, id)
        val digest = hash("$family\n".encodeToByteArray())
        write(
            "shared/overdub/2/desktop.manifest",
            "H\t$id\nuniversal\t$family external $digest \n".toByteArray(),
        )
        write("other/overdub/2/desktop.manifest", byteArrayOf())
        for (app in listOf("shared", "other")) write("$app/overdub/2/core/desktop.manifest", PART)
        File(dir, "gradle/2").mkdirs()
        run("--check")
        val calls = File(dir, "calls.txt")
        val isolated = "-Poverdub.app=:other" in calls.readLines().last()
        write("shared/overdub/2/android.manifest", byteArrayOf())
        run("--check")
        val excluded = "-x :shared:overdubUpdateDesktop" in calls.readText()
        assertTrue(isolated && excluded, calls.readText())
    }

    @Test
    fun `nothing of an earlier run is left`() {
        release("1.4.0", "desktop", "update.ovd", UPDATE)
        run()
        File(dir, "gradle/1.4.0/desktop").deleteRecursively()
        val result = run("--check")
        assertContains(result.stdout, "not built, not possible here or no longer a target")
        assertContains(result.stderr, "none of the targets was built")
        assertEquals(1, result.statusCode)
        assertFalse(updates.exists())
    }

    @Test
    fun `nothing is left of other releases and modules, or if a later release fails`() {
        release("1.3.0", "desktop", "update.ovd", UPDATE)
        release("1.4.0", "desktop", "update.ovd", Overdub.nothing("other"))
        write("other/overdub/1.3.0/desktop.manifest", byteArrayOf())
        write("other/build/overdub/updates/1.3.0/desktop.ovd", UPDATE)
        run("--release", "1.4.0")
        assertFalse(File(dir, "other/build/overdub/updates").exists())

        write("gradle/1.4.0.log", "FAILURE: Build failed.".toByteArray())
        val result = run()
        assertContains(result.stderr, "Gradle failed, so there are no updates for 1.4.0")
        assertFalse(updates.exists(), "the update for 1.3.0 is only a half of the rollout")
    }

    @Test
    fun `an update that was published before stays until it is taken back`() {
        release("1.4.0", "desktop", "update.ovd", Overdub.nothing("f00d"))
        val back = "overdub withdraw and the build: f00d (shared desktop 1.4.0)"
        assertContains(run().stdout, back)
        assertContains(summary.readText(), "and the build&#58; f00d &#40;shared desktop")
        release("1.4.0", "desktop", "update.ovd", UPDATE)
        assertFalse("withdraw" in run().stdout)
    }

    @Test
    fun `two releases with the same build get one update`() {
        release("1.4.0", "desktop", "update.ovd", UPDATE)
        release("1.4.1", "desktop", "update.ovd", UPDATE)
        assertContains(run().stdout, "same app as shared desktop 1.4.0, same update")
        assertContains(summary.readText(), "same app as shared desktop 1&#46;4&#46;0, same update")
        assertTrue(File(updates, "1.4.0/desktop.ovd").exists())
        assertFalse(File(updates, "1.4.1").exists(), "`publish` takes one update for each build")
    }

    @Test
    fun `if Gradle fails, the check fails and says why`() {
        release("1.4.0", "desktop", "refused.txt", "App.kt:3: no entry\n".toByteArray())
        val log = "> Task :a\ne: App.kt:1 wrong type\n\nFAILURE: Build failed.\n* What went wrong:"
        write("gradle/1.4.0.log", log.toByteArray())
        val result = run("--check")
        assertEquals(1, result.statusCode)
        assertContains(result.stdout, "e: App.kt:1 wrong type")
        assertContains(result.stdout, "* What went wrong:")
        assertFalse("> Task" in result.stdout)
        assertFalse("store release" in result.output, "the code does not even compile")
        assertContains(summary.readText(), "could not be built")
    }

    @Test
    fun `a project without a release is a mistake`() {
        assertContains(run("--check").stderr, "found no release")
        assertEquals(1, run("--check").statusCode)
    }

    @Test
    fun `text of a pull request stays text on GitHub`() {
        val nasty = "a|b <img src=x> [c](https://d.e) `f` @g"
        val reasons = (listOf(nasty) + (1..6).map { "reason $it" }).joinToString("\n")
        release("1.4.0", "desktop", "refused.txt", reasons.toByteArray())
        run("--check")
        val markdown = summary.readText()
        assertContains(markdown, "### Overdub\n\nThis needs a store release.\n\n| Release |")
        assertContains(
            markdown,
            "| <code>1&#46;4&#46;0</code> | <code>shared desktop</code> | needs",
        )
        val row = markdown.lines().single { "needs a store release<br>" in it }
        assertContains(
            row,
            "<code>a&#124;b &#60;img src&#61;x&#62; &#91;c&#93;&#40;https&#58;&#47;",
        )
        assertContains(row, "&#96;f&#96; &#64;g</code>")
        assertEquals(4, row.count { it == '|' }, "three columns")
        assertContains(row, "and 2 more")
        assertFalse("reason 5" in markdown)
    }

    private companion object {
        val UPDATE = CliTest.UPDATE.hexToByteArray()
        val PART = "H\tid\nV\tkotlin\n@\t:core\tHost\n".toByteArray()
    }
}
