package at.quickme.overdub.gradle

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

/** The same source gives the same digest and the same build in every folder. */
class KlibTest {
    @Test
    fun `the folder of a build is not a part of a digest, but every text is`() {
        val (app, other) = List(2) { TestApp() }
        assertEquals(digest(app, "EUR"), digest(other, "EUR"))
        assertNotEquals(digest(app, "EUR"), digest(app, "USD"))
        assertNotEquals(digest(app, "EUR", roots = false), digest(other, "EUR", roots = false))
        app.delete()
        other.delete()
    }

    @Test
    fun `a module from the build cache has the folder of another build`() {
        val (app, other) = List(2) { TestApp() }
        val new = "EUR ${System.nanoTime()}" // not in the cache yet
        assertEquals(digest(app, new, "--build-cache"), digest(other, new, "--build-cache"))
        val table = File(other.dir, "$KLIB/default/ir/strings.knt").readBytes().decodeToString()
        assertContains(table, app.dir.name, message = "otherwise this tests nothing")
        app.delete()
        other.delete()
    }

    /** A module for JavaScript, because every computer can build it. The format is the same. */
    private fun digest(
        app: TestApp,
        currency: String,
        vararg arguments: String,
        roots: Boolean = true,
    ): String {
        app.write("gradle.properties", PROPERTIES)
        app.write(
            "build.gradle.kts",
            "plugins { kotlin(\"multiplatform\") version \"2.5.0\" }\nkotlin { js { browser() } }",
        )
        app.write("src/commonMain/kotlin/Core.kt", core(currency))
        app.run("compileKotlinJs", *arguments)
        return digestOf(
            File(app.dir, KLIB),
            SourceFolders(if (roots) listOf(app.dir) else listOf()),
        )
    }

    @Test
    fun `only the path of a source file loses its folder`() {
        val long = "a".repeat(200) + ".kt" // its size needs a second byte
        val (a, b) = List(2) { modules("A.kt", "B.kt", "src/$long") }
        assertEquals(a.digest("$a/src/$long", "EUR"), b.digest("$b/src/$long", "EUR"))
        assertEquals(a.digest("$a/A.kt"), a.digest("$a/A.kt", compact = false))
        for (other in listOf("$a/B.kt", "A.kt", "$a/C.kt")) assertNotEquals(
            a.digest("$a/A.kt"),
            a.digest(other),
            other,
        )
        // not a source file of this build, so it may be a constant
        assertNotEquals(a.digest("/x/C.kt"), a.digest("/y/C.kt"))
        // a constant with the folder is different in every folder, and so is the app
        assertNotEquals(a.digest("$a/data"), b.digest("$b/data"))
        // the same letters, but two other texts
        assertNotEquals(a.digest("ab", "c"), a.digest("a", "bc"))
        // these only end like a source file
        for (text in
            listOf(
                "https://example.org/%s/A.kt",
                "see https://example.org/%s/A.kt",
                "/%s see https://example.org/A.kt",
                "in %s/A.kt",
                "/%s\n/A.kt",
            )) assertNotEquals(a.digest(text.format("v1")), a.digest(text.format("v2")), text)
        for (app in listOf(a, b)) app.delete()
    }

    @Test
    fun `a module has the same digest wherever its build is and wherever it was compiled`() {
        val files = listOf("app/src/A.kt", "app/core/src/A.kt", "app/tools/ui/src/B.kt", "lib/C.kt")
        val folders = arrayOf("app", "app/core", "app/tools", "lib")
        val (here, there) = List(2) { modules(*files.toTypedArray(), folders = folders) }
        for (file in files) {
            val expected = here.digest("$here/$file")
            assertEquals(expected, there.digest("$there/$file"), "$file in another folder")
            assertEquals(expected, here.digest("$there/$file"), "$file from the build cache")
        }
        for (file in files) {
            val expected = here.digest("$here/$file")
            // a second checkout inside of the first one, and it is still there
            val inner = "app/.worktrees/$file"
            here.dir.resolve(file).copyTo(here.dir.resolve(inner))
            assertEquals(expected, here.digest("$here/$inner"), "$file from an inner checkout")
        }
        assertNotEquals(here.digest("$here/${files[0]}"), here.digest("$here/${files[3]}"))
        val moved = modules("app/other/src/A.kt", folders = arrayOf("app", "app/other"))
        assertEquals(
            here.digest("$here/app/core/src/A.kt"),
            moved.digest("$moved/app/other/src/A.kt"),
        )
        for (app in listOf(here, there, moved)) app.delete()
    }

    @Test
    fun `a new file in the app does not change a module that has one with the same path`() {
        // Of an included build only the outer folder is known, and not that of its module.
        val app = modules("lib/core/src/Util.kt", folders = arrayOf("app", "lib"))
        val before = app.digest("$app/lib/core/src/Util.kt")
        File(app.dir, "app/src/Util.kt").also { it.parentFile.mkdirs() }.writeText("")
        assertEquals(before, app.digest("$app/lib/core/src/Util.kt"))
        app.delete()
    }

    /** Source files of some modules, and the digest of texts between them. */
    private class Modules(val dir: File, folders: List<String>) {
        private val folders = SourceFolders(folders.map { File(dir, it) })

        fun digest(vararg texts: String, compact: Boolean = true) =
            textsWithoutRoot(table(listOf(texts.toList()), compact), folders)?.toList()

        fun delete() = dir.deleteRecursively()

        override fun toString(): String = dir.path
    }

    private fun modules(vararg files: String, folders: Array<String> = arrayOf("")): Modules {
        val dir = kotlin.io.path.createTempDirectory("overdub-klib").toFile()
        for (file in files) File(dir, file).also { it.parentFile.mkdirs() }.writeText("")
        return Modules(dir, folders.toList())
    }

    @Test
    fun `a table in another format counts as it is`() {
        val folders = SourceFolders()
        val good = table(listOf(listOf("/a/A.kt", "EUR")), compact = true)
        assertNotNull(textsWithoutRoot(good, folders))
        for (size in good.indices) assertNull(textsWithoutRoot(good.copyOf(size), folders))
        assertNull(textsWithoutRoot(good + 0, folders))
        assertNull(textsWithoutRoot(byteArrayOf(-128, 0, 0, 0), folders))

        val app = TestApp()
        fun digest(content: String): String {
            app.write("klib/default/ir/strings.knt", content)
            return digestOf(File(app.dir, "klib"), folders)
        }
        assertNotEquals(digest("new /a/A.kt EUR"), digest("new /a/A.kt USD"))
        app.delete()
    }

    @Test
    @Tag("apple-resources")
    @EnabledOnOs(OS.MAC)
    fun `an app of two modules is the same build in every folder`() {
        val (first, second) = List(2) { nativeApp() }
        fun build(app: TestApp) = File(app.dir, "overdub/1.0/macosArm64.manifest").readLines()[0]
        for (app in listOf(first, second)) app.run("overdubRelease")
        assertEquals(build(first), build(second))
        val contents = File(first.dir, "overdub/1.0/macosArm64.libraries").readText()
        assertContains(contents, "project ':core' sha256:")
        assertFalse("plain.txt" in contents, "Kotlin does not put it into the app")

        // the release of one computer, the update of another
        File(second.dir, "overdub").deleteRecursively()
        File(first.dir, "overdub").copyRecursively(File(second.dir, "overdub"))
        second.write("src/commonMain/kotlin/App.kt", "fun tea() = \"green tea \" + price()")
        second.run("overdubUpdateMacosArm64", "-Poverdub.mode=patch")
        fun refused() =
            second.runner("overdubUpdateMacosArm64", "-Poverdub.mode=patch").buildAndFail().output
        val core = coreOf(second)
        File(core, "src/commonMain/kotlin/Core.kt").writeText(core("USD"))
        assertContains(refused(), "project ':core' has other code")
        File(core, "src/commonMain/kotlin/Core.kt").writeText(core("EUR"))
        second.write("core/data/src/commonMain/composeResources/files/a.txt", "b")
        val changed = refused()
        assertContains(changed, "composeResources of project ':core:data' has other content")
        assertFalse("project ':core' has" in changed, changed)
        for (app in listOf(first, second)) {
            coreOf(app).deleteRecursively()
            app.delete()
        }
    }

    @Test
    @Tag("apple-files")
    @EnabledOnOs(OS.MAC)
    fun `an app and a library can be two builds in a third one`() {
        val (first, second) =
            List(2) {
                TestApp().apply {
                    val settings = File(dir, "settings.gradle.kts")
                    val repositories = settings.readText().substringBefore("rootProject")
                    settings.writeText("includeBuild(\"app\")\nincludeBuild(\"lib\")\n")
                    write("gradle.properties", PROPERTIES)
                    write("lib/settings.gradle.kts", repositories)
                    val kotlin = "kotlin(\"multiplatform\") version \"2.5.0\""
                    write(
                        "lib/build.gradle.kts",
                        "plugins { $kotlin }\ngroup = \"test\"\nkotlin { macosArm64() }\n",
                    )
                    write("lib/src/commonMain/kotlin/Core.kt", core("EUR"))
                    write("app/settings.gradle.kts", repositories)
                    write(
                        "app/build.gradle.kts",
                        """
                        plugins { $kotlin; id("at.quickme.overdub") version "$version" }
                        overdub { release = "1.0" }
                        kotlin {
                            macosArm64()
                            sourceSets.commonMain.dependencies {
                                implementation("test:lib")
                                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                            }
                        }
                        """,
                    )
                    write("app/src/commonMain/kotlin/App.kt", "fun tea() = \"tea \" + price()")
                    run(":app:overdubRelease")
                }
            }
        fun libraries(app: TestApp) =
            File(app.dir, "app/overdub/1.0/macosArm64.libraries").readText()
        assertContains(libraries(first), "project ':lib' sha256:")
        assertEquals(libraries(first), libraries(second))
        for (app in listOf(first, second)) app.delete()
    }

    /** Next to the app and not in it, and its folder has another name for every app. */
    private fun coreOf(app: TestApp) = File("${app.dir}-core")

    private fun nativeApp() =
        TestApp().apply {
            write("gradle.properties", PROPERTIES)
            append("gradle.properties", "org.jetbrains.compose.experimental.macos.enabled=true")
            val core = "../${coreOf(this).name}"
            append(
                "settings.gradle.kts",
                "include(\":core:data\")\nproject(\":core\").projectDir = file(\"$core\")\n",
            )
            write(
                "$core/build.gradle.kts",
                """
                plugins { kotlin("multiplatform") }
                kotlin {
                    macosArm64()
                    sourceSets.commonMain.dependencies { implementation(project(":core:data")) }
                }
                """,
            )
            write("$core/src/commonMain/kotlin/Core.kt", core("EUR"))
            write(
                "core/data/build.gradle.kts",
                """
                plugins {
                    kotlin("multiplatform")
                    kotlin("plugin.compose")
                    id("org.jetbrains.compose")
                }
                kotlin {
                    macosArm64()
                    sourceSets.commonMain.dependencies {
                        implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                        implementation("org.jetbrains.compose.components:components-resources:1.13.0")
                    }
                }
                """,
            )
            write("core/data/src/commonMain/composeResources/files/a.txt", "a")
            write(
                "build.gradle.kts",
                """
                plugins {
                    kotlin("multiplatform") version "2.5.0"
                    kotlin("plugin.compose") version "2.5.0" apply false
                    id("org.jetbrains.compose") version "1.13.0" apply false
                    id("at.quickme.overdub") version "$version"
                }
                overdub { release = "1.0" }
                kotlin {
                    macosArm64()
                    sourceSets.commonMain.dependencies {
                        implementation(project(":core"))
                        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                    }
                }
                """,
            )
            write("src/commonMain/kotlin/App.kt", "fun tea() = \"tea \" + price()")
            write("src/commonMain/resources/plain.txt", "plain")
        }

    private fun core(currency: String) =
        "inline fun twice(x: () -> Int) = x() + x()\nfun price() = \"\${twice { 2 }} $currency\"\n"

    private companion object {
        const val KLIB = "build/classes/kotlin/js/main"
        const val PROPERTIES = "org.gradle.jvmargs=-Xmx1g\norg.gradle.workers.max=2\n"

        /** What the compiler writes: for every file of the source the texts in it. */
        private fun table(files: List<List<String>>, compact: Boolean): ByteArray {
            fun array(parts: List<ByteArray>, compact: Boolean): ByteArray {
                val out = ByteArrayOutputStream()
                val data = DataOutputStream(out)
                data.writeInt(if (compact) -parts.size else parts.size)
                for (part in parts) {
                    var size = part.size
                    if (!compact) data.writeInt(size)
                    else {
                        while (size > 0x7f) {
                            data.writeByte(size and 0x7f or 0x80)
                            size = size shr 7
                        }
                        data.writeByte(size)
                    }
                }
                parts.forEach(data::write)
                return out.toByteArray()
            }
            return array(
                files.map { texts -> array(texts.map { it.toByteArray() }, compact) },
                compact = false,
            )
        }
    }
}
