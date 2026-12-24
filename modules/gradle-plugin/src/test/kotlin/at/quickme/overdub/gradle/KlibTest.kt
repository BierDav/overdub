package at.quickme.overdub.gradle

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
        val folders = listOf(app.dir.path, app.dir.canonicalPath)
        return digestOf(File(app.dir, KLIB), if (roots) folders else emptyList())
    }

    @Test
    fun `only the path of a source file loses its folder`() {
        fun of(root: String, vararg texts: String, compact: Boolean = true) =
            textsWithoutRoot(table(listOf(texts.toList()), compact), listOf(root))
        val long = "/src/" + "a".repeat(200) + ".kt" // its size needs a second byte
        assertContentEquals(of("/a", "/a$long", "EUR"), of("/home/b/", "/home/b$long", "EUR"))
        assertContentEquals(of("/a", "/a/A.kt"), of("/a", "/a/A.kt", compact = false))
        for (other in listOf("/a/B.kt", "A.kt", "/b/A.kt", "/ab/A.kt")) assertNotEquals(
            of("/a", "/a/A.kt")?.toList(),
            of("/a", other)?.toList(),
            other,
        )
        // not a source file of this build, so it may be a constant
        assertNotEquals(of("/a", "/x/A.kt")?.toList(), of("/a", "/y/A.kt")?.toList())
        // a constant with the folder is different in every folder, and so is the app
        assertNotEquals(of("/a", "/a/data")?.toList(), of("/b", "/b/data")?.toList())
        // the same letters, but two other texts
        assertNotEquals(of("/a", "ab", "c")?.toList(), of("/a", "a", "bc")?.toList())
    }

    @Test
    fun `a table in another format counts as it is`() {
        val good = table(listOf(listOf("/a/A.kt", "EUR")), compact = true)
        assertNotNull(textsWithoutRoot(good, listOf("/a")))
        for (size in good.indices) assertNull(textsWithoutRoot(good.copyOf(size), listOf("/a")))
        assertNull(textsWithoutRoot(good + 0, listOf("/a")))
        assertNull(textsWithoutRoot(byteArrayOf(-128, 0, 0, 0), listOf("/a")))

        val app = TestApp()
        fun digest(content: String): String {
            app.write("klib/default/ir/strings.knt", content)
            return digestOf(File(app.dir, "klib"), listOf("/a"))
        }
        assertNotEquals(digest("new /a/A.kt EUR"), digest("new /a/A.kt USD"))
        app.delete()
    }

    @Test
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
        second.write("core/src/commonMain/kotlin/Core.kt", core("USD"))
        assertContains(
            second.runner("overdubUpdateMacosArm64", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':core' has other code",
        )
        first.delete()
        second.delete()
    }

    private fun nativeApp() =
        TestApp().apply {
            write("gradle.properties", PROPERTIES)
            append("settings.gradle.kts", "include(\":core\")\n")
            write(
                "core/build.gradle.kts",
                "plugins { kotlin(\"multiplatform\") }\nkotlin { macosArm64() }\n",
            )
            write("core/src/commonMain/kotlin/Core.kt", core("EUR"))
            write(
                "build.gradle.kts",
                """
                plugins {
                    kotlin("multiplatform") version "2.5.0"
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

    private companion object {
        const val KLIB = "build/classes/kotlin/js/main"
        const val PROPERTIES = "org.gradle.jvmargs=-Xmx1g\norg.gradle.workers.max=2\n"
    }
}
