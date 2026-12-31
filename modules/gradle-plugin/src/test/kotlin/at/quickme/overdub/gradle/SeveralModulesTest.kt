package at.quickme.overdub.gradle

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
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
    fun `a release keeps the commit that it was built from`() {
        fun git(vararg words: String) =
            app.output(
                "git",
                *arrayOf("-c", "user.name=a", "-c", "user.email=a", "-c", "commit.gpgsign=false"),
                *words,
            )
        project("jvm(\"desktop\")")
        app.write("app/src/desktopMain/kotlin/Main.kt", MAIN)
        app.write(".gitignore", "build\n.gradle\n.kotlin\n")
        app.write("ios/project.yml", "a")
        write(old = true)
        git("init", "--quiet")
        git("add", ".")
        git("commit", "--quiet", "--message", "a")
        val built = git("rev-parse", "HEAD")
        app.run("overdubRelease")
        val kept = File(app.dir, "app/overdub/1.0/desktop.commit")
        assertEquals(built, kept.readText().trim())

        // Gradle makes the same build from a later commit, but the store still has the first one.
        git("add", ".")
        git("commit", "--quiet", "--message", "b")
        app.run("overdubRelease")
        assertEquals(built, kept.readText().trim())

        // Nobody could say later what was in a build of files without a commit.
        kept.parentFile.deleteRecursively()
        app.write("ios/project.yml", "b")
        app.run("overdubRelease")
        assertTrue(File(kept.parentFile, "desktop.manifest").exists())
        assertFalse(kept.exists())
        app.delete()
    }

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
                listOf("feature/home/desktop.manifest", "keys"),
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

    /** The app was built somewhere else, for example in CI. */
    @Test
    fun `hot reload compares with a kept release without a build of its own`() {
        project("jvm(\"desktop\")")
        app.write("app/src/desktopMain/kotlin/Main.kt", MAIN)
        app.append("app/build.gradle.kts", CLASSPATH)
        write(old = true)
        app.run("overdubRelease", ":app:classpath")
        installAt("installed")
        val classpath = File(app.dir, "app/build/classpath.txt").readText()
        for (module in listOf("app", "core", "design", "feature/home")) File(
                app.dir,
                "$module/build",
            )
            .deleteRecursively()
        app.write("app/build/classpath.txt", classpath)

        write(old = false)
        app.run("overdubUpdateDesktop", "-Poverdub.mode=dev", "-Poverdub.dev.release=1.0")
        assertEquals(NEW, start("app/build/overdub/dev/desktop/update.ovd"))
        assertFalse(File(app.dir, "app/build/overdub/installed").exists(), "nothing else is built")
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
        app.write("new/src/commonMain/kotlin/New.kt", "public fun news(): Int = 1")
        app.append(
            "app/build.gradle.kts",
            "kotlin { sourceSets.commonMain.dependencies { implementation(project(\":new\")) } }",
        )
        assertContains(refused(), "the module ':new' is new in the app")
        app.delete()
    }

    /** The code of `:design` looks the same, but it contains or calls something old. */
    @Test
    fun `a module without the plugin can see another one through api`() {
        project("jvm(\"desktop\")")
        val home = File(app.dir, "feature/home/build.gradle.kts")
        home.writeText(home.readText().replace("implementation(project", "api(project"))
        app.write(
            "design/build.gradle.kts",
            module(target, plugin = false, uses = "implementation(project(\":feature:home\"))"),
        )
        write(old = true)
        val core = File(app.dir, "core/src/commonMain/kotlin/Core.kt")
        val old = "public fun tax(rate: Int = 1): Int = rate\npublic var start: Int = 1\n"
        core.appendText(old)
        app.write(
            "design/src/commonMain/kotlin/Design.kt",
            "import core.*\nfun frame(s: String) = s + tax() + start",
        )
        app.run("overdubRelease")
        val text = core.readText()
        for ((from, to) in
            listOf("rate: Int = 1" to "rate: Int = 2", "start: Int = 1" to "start: Int = 2")) {
            core.writeText(text.replace(from, to))
            val refused =
                app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output
            assertContains(refused, "the module ':core' changed ")
            assertContains(refused, "and project ':design' uses this module without the plugin")
        }
        app.delete()
    }

    /** Java copies the value of a constant, and no update can change that copy. */
    @Test
    fun `Java code that uses Kotlin code is like a module without the plugin`() {
        project("jvm(\"desktop\")")
        write(old = true)
        // on its own it would refuse the same changes
        app.write("design/build.gradle.kts", module(target, plugin = false))
        app.write("design/src/commonMain/kotlin/Design.kt", "fun frame(s: String) = s")
        val core = File(app.dir, "core/src/commonMain/kotlin/Core.kt")
        core.appendText("public const val LIMIT: Int = 1\ninternal const val INSIDE: Int = 1\n")
        app.write(
            "feature/home/src/desktopMain/java/home/Limits.java",
            "package home;\npublic class Limits { public static int limit() { return core.CoreKt.LIMIT; } }",
        )
        app.write(
            "core/src/desktopMain/java/core/Own.java",
            "package core;\npublic class Own { public static int limit() { return CoreKt.INSIDE; } }",
        )
        app.run("overdubRelease")
        val text = core.readText()
        fun refused(changed: String): String {
            core.writeText(changed)
            return app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output
        }
        val limit = refused(text.replace("LIMIT: Int = 1", "LIMIT: Int = 2"))
        assertContains(limit, "Java code in the module ':feature:home'")
        assertContains(limit, "Java code in the module ':core'")
        val inside = refused(text.replace("INSIDE: Int = 1", "INSIDE: Int = 2"))
        assertContains(inside, "Java code in the module ':core'")
        // Kotlin hides what is internal, but Java can use it in every module.
        assertContains(inside, "Java code in the module ':feature:home'")
        core.writeText(text.replace("\"\$cents ct\"", "\"\$cents\""))
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        app.delete()
    }

    @Test
    fun `a module that is only there to compile another one`() {
        project("jvm(\"desktop\")")
        app.write("app/src/desktopMain/kotlin/Main.kt", MAIN)
        app.append("app/build.gradle.kts", CLASSPATH)
        val home = File(app.dir, "feature/home/build.gradle.kts")
        home.writeText(home.readText().replace("implementation(project", "compileOnly(project"))
        app.append(
            "app/build.gradle.kts",
            "kotlin { sourceSets.commonMain.dependencies { implementation(project(\":core\")) } }",
        )
        write(old = true)
        app.run("overdubRelease", ":app:classpath")
        installAt("installed")
        assertEquals(OLD, start())
        app.append("app/src/commonMain/kotlin/App.kt", "fun more() = 1")
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        write(old = false)
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        assertEquals(NEW, start("app/build/overdub/patch/desktop/update.ovd"))

        // nobody brings this one into the app
        app.append("settings.gradle.kts", "include(\":tools\")")
        app.write("tools/build.gradle.kts", module(target))
        app.write("tools/src/commonMain/kotlin/Tools.kt", "public fun tool(): Int = 1")
        app.append(
            "feature/home/build.gradle.kts",
            "kotlin { sourceSets.commonMain.dependencies { compileOnly(project(\":tools\")) } }",
        )
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "the release has no files of the module ':tools', which this one only uses to compile",
        )
        app.delete()
    }

    /** Neither of them brings it into the app, so Gradle does not list them as its users. */
    @Test
    fun `code that was only compiled against a module`() {
        project("jvm(\"desktop\")")
        write(old = true)
        for (module in listOf("design", "feature/home")) {
            val file = File(app.dir, "$module/build.gradle.kts")
            file.writeText(file.readText().replace("implementation(project", "compileOnly(project"))
        }
        app.append(
            "app/build.gradle.kts",
            "kotlin { sourceSets.commonMain.dependencies { implementation(project(\":core\")) } }",
        )
        val core = File(app.dir, "core/src/commonMain/kotlin/Core.kt")
        core.appendText(
            "public fun rate(x: String = \"red\"): String = x\npublic const val LIMIT: Int = 1\n"
        )
        app.write(
            "design/src/commonMain/kotlin/Design.kt",
            "import core.*\nfun frame(s: String) = s + rate()",
        )
        app.write(
            "feature/home/src/desktopMain/java/home/Limits.java",
            "package home;\npublic class Limits { public static int limit() { return core.CoreKt.LIMIT; } }",
        )
        app.run("overdubRelease")
        val text = core.readText()
        fun refused(from: String, to: String): String {
            core.writeText(text.replace(from, to))
            return app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output
        }
        val rate = refused("\"red\"", "\"green\"")
        assertContains(rate, "the module ':core' changed the default value core/rate(")
        assertContains(rate, "project ':design' uses this module without the plugin")
        val limit = refused("LIMIT: Int = 1", "LIMIT: Int = 2")
        assertContains(limit, "the module ':core' changed core/<get-LIMIT>()")
        assertContains(limit, "Java code in the module ':feature:home'")
        core.writeText(text.replace("\"\$cents ct\"", "\"\$cents\""))
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        app.delete()
    }

    /**
     * A module for data has no composables, so nothing brings the two parts of Overdub in order.
     */
    @Test
    fun `an update calls a library in a module without the compiler plugin of Compose`() {
        project("jvm(\"desktop\")")
        write(old = true)
        app.write(
            "core/build.gradle.kts",
            module(target, uses = "implementation(\"com.squareup.okio:okio:3.17.0\")"),
        )
        fun code(sum: String) =
            """
            package core

            import okio.ByteString.Companion.encodeUtf8

            public fun sum(text: String): String = text.encodeUtf8()$sum.hex()
            """
        app.write("core/src/commonMain/kotlin/Sum.kt", code(""))
        app.run("overdubRelease")
        app.write("core/src/commonMain/kotlin/Sum.kt", code(".md5()"))
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        app.delete()
    }

    @Test
    fun `only one module of an app can have a release`() {
        project("jvm(\"desktop\")")
        write(old = true)
        app.append("core/build.gradle.kts", "overdub { release = \"1.0\" }")
        val message = app.runner(":app:overdubRelease").buildAndFail().output
        assertContains(message, "':app' and ':core' both have overdub { release")
        assertContains(message, "only in the module that starts the app")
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
        project(ANDROID_TARGET)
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
    @Tag("apple-modules")
    @EnabledOnOs(OS.MAC)
    fun `one update changes several modules of an executable`() {
        project("macosArm64 { binaries.executable { entryPoint = \"main\" } }")
        for (module in listOf("core", "design", "feature/home")) {
            val file = File(app.dir, "$module/build.gradle.kts")
            // The JVM code of a module would fit, too, and nobody would notice.
            val targets = "(); jvm(\"server\")"
            file.writeText(file.readText().replace(Regex(" \\{ binaries.*"), targets))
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
        assertSameElsewhere()

        // Kotlin/Native calls the same one everywhere, no matter which module a caller sees
        app.append("feature/home/src/commonMain/kotlin/Home.kt", "public fun twice(): Int = 1")
        app.write(
            "core/src/commonMain/kotlin/Twice.kt",
            "package home\npublic fun twice(): Int = 2",
        )
        assertContains(
            app.runner("overdubUpdateMacosArm64", "-Poverdub.mode=patch").buildAndFail().output,
            "':core' and ':feature:home' both have the function home/twice()",
        )
        app.delete()
    }

    /** Nothing but the target says which of the files of a module belong to the app. */
    @Test
    @Tag("apple-modules")
    @EnabledOnOs(OS.MAC)
    fun `modules with more targets than the app`() = compilesOnly(others = "")

    @Test
    @Tag("apple-modules")
    @EnabledOnOs(OS.MAC)
    @EnabledIfEnvironmentVariable(named = "ANDROID_HOME", matches = ".+")
    fun `an app for Android and iOS`() = compilesOnly(others = ANDROID_TARGET, "AndroidMain")

    /** The update for each target needs the compilation for that one, and no other. */
    private fun compilesOnly(others: String, vararg more: String) {
        project("$others; iosArm64(); iosSimulatorArm64()")
        for (module in listOf("core", "design", "feature/home")) {
            val file = File(app.dir, "$module/build.gradle.kts")
            val targets = "jvm(); wasmJs { browser() }; macosArm64(); iosArm64();"
            file.writeText(file.readText().replace("iosArm64();", targets))
        }
        // A module without Overdub offers its Compose resources for each target, too.
        val compose = "id(\"org.jetbrains.compose\")"
        val root = File(app.dir, "build.gradle.kts")
        val all = "plugins {\n$compose version \"1.13.0\" apply false"
        root.writeText(root.readText().replace("plugins {", all))
        val design = File(app.dir, "design/build.gradle.kts")
        val both = "kotlin(\"plugin.compose\")\n$compose"
        design.writeText(design.readText().replace("plugins {", "plugins {\n$both"))
        write(old = true)
        for (target in listOf("KotlinIosArm64", "KotlinIosSimulatorArm64") + more) {
            val update = "overdubUpdate" + target.removePrefix("Kotlin").removeSuffix("Main")
            val tasks = app.run(update, "-Poverdub.mode=patch", "--dry-run").output
            for (module in listOf(":core", ":feature:home")) assertEquals(
                listOf("$module:compile$target"),
                Regex("$module:compile\\w+").findAll(tasks).map { it.value }.toList(),
            )
        }
        app.delete()
    }

    /** Updates are often built on another computer than the app: nothing may depend on a folder. */
    private fun assertSameElsewhere() {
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
                .filter { it.isFile }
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
        const val ANDROID_TARGET =
            """
            android {
                namespace = "test" + project.path.replace(":", ".")
                compileSdk { version = release(37) { minorApiLevel = 1 } }
                minSdk = 26
            }
            """
        const val ANDROID = "id(\"com.android.kotlin.multiplatform.library\")"
        const val OLD = "[tea 1 250 ct!]"
        const val NEW = "[tea new, cake sweet 4 2.5 EUR!] now"

        const val MAIN =
            """
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import java.io.File

            @OptIn(at.quickme.overdub.OverdubInternalApi::class)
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

            @OptIn(at.quickme.overdub.OverdubInternalApi::class)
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
