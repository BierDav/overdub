package at.quickme.overdub.gradle

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

/**
 * An app of four modules: `:app` uses `:feature:home` and `:design`, and both use `:core`. Only
 * `:app` starts, and only `:design` does not have the plugin.
 */
class SeveralModulesTest {
    private val app = TestApp()

    @Test
    fun `one update changes several modules`() {
        project("jvm(\"desktop\")")
        app.write("app/src/desktopMain/kotlin/Main.kt", MAIN)
        app.append("app/build.gradle.kts", CLASSPATH)
        write(old = true)
        val release = app.run("overdubRelease", ":app:classpath").output
        assertFalse(":core:overdubReleaseDesktop" in release, "only the app has releases")
        val kept = File(app.dir, "app/overdub/1.0")
        assertEquals(
            listOf("core/desktop.manifest", "desktop.libraries", "desktop.manifest") +
                "feature/home/desktop.manifest",
            kept.walk().filter { it.isFile }.map { it.relativeTo(kept).path }.sorted().toList(),
        )
        val libraries = File(kept, "desktop.libraries").readText()
        assertContains(libraries, "project ':design' sha256:")
        assertFalse("project ':core'" in libraries, "updates can change it")
        installAt("installed")
        assertEquals(OLD, start())

        write(old = false)
        val first = app.run("overdubUpdateDesktop", "-Poverdub.mode=patch").output
        assertContains(first, "Configuration cache entry stored")
        assertEquals(OLD, start())
        assertEquals(NEW, start("app/build/overdub/patch/desktop/update.ovd"))
        val again = app.run("overdubUpdateDesktop", "-Poverdub.mode=patch").output
        assertContains(again, "Configuration cache entry reused")
        assertContains(again, ":core:compileKotlinDesktop UP-TO-DATE")

        // hot reload compares with the last normal build of every module
        app.run("overdubUpdateDesktop", "-Poverdub.mode=dev")
        assertEquals(NEW, start("app/build/overdub/dev/desktop/update.ovd"))

        app.write("design/src/commonMain/kotlin/Design.kt", "fun frame(s: String) = \"<\$s>\"")
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':design' has other code",
        )
        write(old = true)
        app.run("compileKotlinDesktop")
        assertEquals(OLD, start())
        app.delete()
    }

    @Test
    fun `what cannot be right is refused with the name of the module`() {
        project("jvm(\"desktop\")")
        write(old = true)
        app.run("overdubRelease")
        assertSameElsewhere()

        // `:design` contains a copy of it
        val core = File(app.dir, "core/src/commonMain/kotlin/Core.kt")
        val text = core.readText()
        core.writeText(text.replace("String = \"!\"", "String = \"?\""))
        fun refused() =
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output
        assertContains(refused(), "project ':design' has other code")
        core.writeText(text.replace("fun price(cents: Int)", "fun price(cents: Int = 5)"))
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        core.writeText(text)

        // a module that is not in the release
        app.append("settings.gradle.kts", "include(\":new\")")
        app.write("new/build.gradle.kts", module(target))
        app.write("new/src/commonMain/kotlin/New.kt", "fun news() = 1")
        app.append(
            "app/build.gradle.kts",
            "kotlin { sourceSets.commonMain.dependencies { implementation(project(\":new\")) } }",
        )
        assertContains(refused(), "the module ':new' is new in the app")
        app.delete()
    }

    @Test
    fun `without a release nothing is kept, and the message says where it belongs`() {
        project("jvm(\"desktop\")")
        write(old = true)
        val build = File(app.dir, "app/build.gradle.kts")
        build.writeText(build.readText().replace("release = \"1.0\"", ""))
        val message = "set overdub { release"
        assertContains(app.runner("overdubRelease").buildAndFail().output, message)
        app.write(
            "app/src/commonMain/kotlin/Host.kt",
            "val host = at.quickme.overdub.app.OverdubApp",
        )
        assertContains(
            app.runner(":app:compileKotlinDesktop").buildAndFail().output,
            "Only the module that starts the app has it",
        )
        app.delete()
    }

    /** A module for Android offers its classes in many forms, unlike one for the desktop. */
    @Test
    @EnabledIfEnvironmentVariable(named = "ANDROID_HOME", matches = ".+")
    fun `one update changes several modules of an Android app`() {
        project(
            """
            android {
                namespace = "test" + project.path.replace(":", ".")
                compileSdk { version = release(37) { minorApiLevel = 1 } }
                minSdk = 26
            }
            """
        )
        write(old = true)
        app.run("overdubRelease")
        write(old = false)
        app.run("overdubUpdateAndroid", "-Poverdub.mode=patch")
        val output = File(app.dir, "app/build/overdub/patch/android")
        assertTrue(File(output, "update.ovd").exists())
        val report = File(output, "report.txt").readText()
        for (module in listOf(":core", ":feature:home")) assertContains(report, "module $module: ")
        app.write("design/src/commonMain/kotlin/Design.kt", "fun frame(s: String) = \"<\$s>\"")
        assertContains(
            app.runner("overdubUpdateAndroid", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':design' has other code",
        )
        app.delete()
    }

    /** The same round as machine code, where the libraries of a module are something else. */
    @Test
    @EnabledOnOs(OS.MAC)
    fun `one update changes several modules of an executable`() {
        project("macosArm64 { binaries.executable { entryPoint = \"main\" } }")
        for (module in listOf("core", "design", "feature/home")) {
            val file = File(app.dir, "$module/build.gradle.kts")
            file.writeText(file.readText().replace(Regex(" \\{ binaries.*"), "()"))
        }
        app.write("app/src/macosMain/kotlin/Main.kt", NATIVE_MAIN)
        write(old = true)
        app.run(":app:linkDebugExecutableMacosArm64", "overdubRelease")
        val program = "app/build/bin/macosArm64/debugExecutable/app.kexe"
        assertEquals(OLD, app.output(program))
        write(old = false)
        app.run("overdubUpdateMacosArm64", "-Poverdub.mode=patch")
        assertEquals(OLD, app.output(program))
        assertEquals(
            NEW,
            app.output(program, "app/build/overdub/patch/macosArm64/update.ovd"),
        )
        write(old = true)
        assertSameElsewhere(".manifest")
        app.delete()
    }

    /**
     * Updates are often built on another computer than the app, so nothing may depend on a folder.
     *
     * @param files the end of their names
     */
    private fun assertSameElsewhere(files: String = "") {
        val copy = TestApp()
        app.dir
            .walkTopDown()
            .onEnter { it.name !in setOf("build", ".gradle", ".kotlin", "overdub") }
            .filter { it.isFile }
            .forEach { copy.write(it.relativeTo(app.dir).path, it.readText()) }
        copy.run("overdubRelease")
        fun kept(app: TestApp): Set<String> {
            val dir = File(app.dir, "app/overdub")
            return dir.walk()
                .filter { it.isFile && it.name.endsWith(files) }
                .flatMapTo(HashSet()) { f ->
                    f.readLines().map { "${f.relativeTo(dir).path}: $it" }
                }
        }
        assertTrue(kept(app).isNotEmpty())
        assertEquals(emptySet(), kept(app) - kept(copy))
        assertEquals(emptySet(), kept(copy) - kept(app))
        copy.delete()
    }

    private fun module(target: String, plugin: Boolean = true, uses: String = "") =
        """
        plugins {
            kotlin("multiplatform")
            $android
            ${if (plugin) "id(\"at.quickme.overdub\")" else ""}
        }
        kotlin {
            // what Overdub generates has to be fine in a strict library module
            explicitApiWarning()
            compilerOptions { allWarningsAsErrors = ${plugin} }
            $target
            sourceSets.commonMain.dependencies { $uses }
        }
        """

    private fun project(target: String) {
        this.target = target
        app.write(
            "gradle.properties",
            "org.gradle.jvmargs=-Xmx1g\norg.gradle.configuration-cache=true\norg.gradle.parallel=true\n",
        )
        app.append(
            "settings.gradle.kts",
            "include(\":app\", \":core\", \":design\", \":feature:home\")",
        )
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.5.0" apply false
                kotlin("plugin.compose") version "2.5.0" apply false
                ${if (android.isEmpty()) "" else "$android version \"9.5.3\" apply false"}
                id("at.quickme.overdub") version "${app.version}" apply false
            }
            """,
        )
        app.write("core/build.gradle.kts", module(target))
        app.write(
            "design/build.gradle.kts",
            module(target, plugin = false, uses = "implementation(project(\":core\"))"),
        )
        app.write(
            "feature/home/build.gradle.kts",
            module(target, uses = "implementation(project(\":core\"))"),
        )
        app.write(
            "app/build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform")
                kotlin("plugin.compose")
                $android
                id("at.quickme.overdub")
            }
            overdub { release = "1.0" }
            kotlin {
                $target
                sourceSets.commonMain.dependencies {
                    implementation(project(":feature:home"))
                    implementation(project(":design"))
                    implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                }
            }
            """,
        )
        app.write(
            "design/src/commonMain/kotlin/Design.kt",
            "import core.*\nfun frame(s: String) = \"[\$s\" + END + \"]\"",
        )
    }

    /** `:app` is not compiled against `:core` and still gets its changes. */
    private fun write(old: Boolean) {
        app.write(
            "core/src/commonMain/kotlin/Core.kt",
            """
            package core

            public const val END: String = "!"
            public fun price(cents: Int): String = ${if (old) "\"\$cents ct\"" else "euro(cents)"}
            ${if (old) "" else "public fun euro(cents: Int): String = \"\${cents / 100.0} EUR\""}
            public interface Item {
                public val name: String
                ${if (old) "" else "public val note: String get() = \"new\""}
            }
            public class Basket(public val items: List<Item>) {
                public fun size(): Int = items.size ${if (old) "" else "* factor"}
                ${if (old) "" else "private val factor = 2"}
            }
            """,
        )
        app.write(
            "feature/home/src/commonMain/kotlin/Home.kt",
            """
            package home

            import core.*

            private class Tea(override val name: String) : Item
            ${if (old) "" else "private class Cake : Item { override val name = \"cake\"; override val note = \"sweet\" }"}

            public fun home(): String {
                val basket = Basket(listOf(Tea("tea")${if (old) "" else ", Cake()"}))
                return basket.items.joinToString { it.name ${if (old) "" else "+ \" \" + it.note"} } +
                    " " + basket.size() + " " + price(250)
            }
            """,
        )
        app.write(
            "app/src/commonMain/kotlin/App.kt",
            """
            import home.home

            fun text(): String = frame(home()) ${if (old) "" else "+ \" now\""}
            """,
        )
    }

    /** An update must not touch what is installed, so the tests start a copy of it. */
    private fun installAt(name: String) {
        val files = File(app.dir, "app/build/classpath.txt").readText().split(File.pathSeparator)
        val copies =
            files.withIndex().map { (i, path) ->
                File(app.dir, "$name/$i-${File(path).name}").also { File(path).copyRecursively(it) }
            }
        File(app.dir, "$name/classpath.txt").writeText(copies.joinToString(File.pathSeparator))
        assertTrue(copies.isNotEmpty())
    }

    private fun start(vararg arguments: String): String =
        app.output(
            File(System.getProperty("java.home"), "bin/java").path,
            "-cp",
            File(app.dir, "installed/classpath.txt").readText(),
            "MainKt",
            *arguments,
        )

    private var target = ""
    private val android
        get() = if ("android" in target) ANDROID else ""

    private companion object {
        const val ANDROID = "id(\"com.android.kotlin.multiplatform.library\")"
        const val OLD = "[tea 1 250 ct!]"
        const val NEW = "[tea new, cake sweet 4 2.5 EUR!] now"

        const val MAIN =
            """
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import java.io.File

            fun main(arguments: Array<String>) {
                arguments.firstOrNull()?.let { Overdub.install(Overdub.parse(File(it).readBytes(), OverdubApp)) }
                println(text())
            }
            """

        const val NATIVE_MAIN =
            """
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import kotlinx.cinterop.*
            import platform.posix.*

            @OptIn(ExperimentalForeignApi::class)
            private fun read(path: String): ByteArray {
                val file = fopen(path, "rb") ?: error("no file " + path)
                val bytes = ArrayList<Byte>()
                while (true) {
                    val c = fgetc(file)
                    if (c == EOF) break
                    bytes += c.toByte()
                }
                fclose(file)
                return bytes.toByteArray()
            }

            fun main(arguments: Array<String>) {
                arguments.firstOrNull()?.let { Overdub.install(Overdub.parse(read(it), OverdubApp)) }
                println(text())
            }
            """

        const val CLASSPATH =
            """
            tasks.register("classpath") {
                val file = layout.buildDirectory.file("classpath.txt")
                val classes = files(layout.buildDirectory.dir("classes/kotlin/desktop/main"))
                val files = classes + files(configurations.named("desktopRuntimeClasspath"))
                dependsOn("compileKotlinDesktop")
                inputs.files(files)
                outputs.file(file)
                doLast { file.get().asFile.writeText(files.asPath) }
            }
            """
    }
}
