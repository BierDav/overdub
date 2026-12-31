package at.quickme.overdub.gradle

import java.io.File
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.opentest4j.AssertionFailedError

/** Uses the published plugin in a small app, the way an app project does. */
class OverdubPluginTest {
    private val app = TestApp()
    private val dir = app.dir

    @Test
    fun `only an app with hot reload knows the computer, and always the same one`() {
        app.write("gradle.properties", "org.gradle.configuration-cache=true\n")
        fun hostWith(dependency: String): String {
            app.write("build.gradle.kts", build("1.10.2", dependency))
            app.run("clean", "generateOverdubSources")
            return File(dir, "build/generated/overdub/commonMain/kotlin/OverdubApp.kt").readText()
        }
        val key = File(dir, ".gradle/overdub/dev.key")
        assertFalse("devServer" in hostWith(""))
        assertFalse(key.exists())

        val dev = """implementation("at.quickme.overdub:overdub-dev:${app.version}")"""
        val host = hostWith(dev)
        val (secret, public) = key.readLines()
        assertContains(host, "override val devServer: String get() = \"$public\"")
        assertFalse(secret in host)
        assertEquals(host, hostWith(dev))
        assertEquals(host, hostWith(dev.replace("overdub-dev", "overdub-dev-ui")))
        assertFalse("devServer" in hostWith(""), "the key alone does not count")
    }

    @Test
    fun `unsupported Kotlin compiler does not get the nearest artifact`() {
        app.write(
            "build.gradle.kts",
            build("1.10.2") +
                """
            @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class,
                org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi::class)
            fun selectCompiler() { kotlin.compilerVersion.set("2.4.20") }
            selectCompiler()
        """,
        )
        val failure = app.runner("compileKotlinDesktop").buildAndFail()
        assertContains(failure.output, "Overdub supports Kotlin 2.5.0 and 2.4.21")
        assertContains(failure.output, "2.4.20")
        app.delete()
    }

    @Test
    fun `earlier Kotlin builds a store app and runs its update`() {
        app.write("build.gradle.kts", build("1.10.2", kotlin = "2.4.21"))
        app.write("src/commonMain/kotlin/App.kt", code("\"old\""))
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        write(File(dir, "libs/plain.jar").also { it.parentFile.mkdirs() })
        val build =
            app.run(
                "overdubRelease",
                "classpath",
                "dependencies",
                "--configuration",
                "kotlinCompilerPluginClasspathDesktopMain",
            )
        assertContains(build.output, "at.quickme.overdub:overdub-compiler-kotlin24:${app.version}")
        assertContains(File(dir, "overdub/1.0/desktop.manifest").readText(), "kotlin 2.4.21")
        app.write("src/commonMain/kotlin/App.kt", code("\"updated\""))
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        val installed = File(dir, CLASSES)
        assertEquals("old", start(installed))
        assertEquals("updated", start(installed, "build/overdub/patch/desktop/update.ovd"))
        app.delete()
    }

    /** Such as a secret that only the build for the store gets, or keys that are newer. */
    @Test
    fun `an update reads the keys of the installed app`() {
        val keys =
            "publicKeys = providers.gradleProperty(\"keys\").map { it.split(',') }.orElse(emptyList())"
        app.write("build.gradle.kts", build("1.10.2") + "\noverdub { $keys }")
        val count = "at.quickme.overdub.app.OverdubApp.publicKeys.size"
        app.write("src/commonMain/kotlin/App.kt", code("\"old\" + $count"))
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        app.run("overdubRelease", "classpath", "-Pkeys=${BuildFileTest.KEY}")
        val update = arrayOf("overdubUpdateDesktop", "-Poverdub.mode=patch")
        app.write("src/commonMain/kotlin/App.kt", code("\"updated\" + $count"))
        val installed = File(dir, CLASSES)
        assertEquals("old1", start(installed))
        for (now in listOf("", "-Pkeys=${BuildFileTest.KEY},${BuildFileTest.OTHER_KEY}")) {
            app.run(*update, *listOf(now).filter { it != "" }.toTypedArray())
            assertEquals("updated1", start(installed, "build/overdub/patch/desktop/update.ovd"))
        }

        // hot reload of the last normal build, without the keys that it had
        app.run("overdubUpdateDesktop", "-Poverdub.mode=dev")
        assertEquals("updated1", start(installed, "build/overdub/patch/desktop/update.ovd"))

        // a store build of 0.1.0-beta.10
        val manifest = File(dir, "overdub/1.0/desktop.manifest")
        manifest.writeText(
            manifest
                .readLines()
                .filter { "ublicKeys" !in it && "keysOfInstalledApp" !in it }
                .joinToString("") { "$it\n" }
        )
        val refused = app.runner(*update).buildAndFail()
        assertContains(
            refused.output,
            "build the update with the overdub { publicKeys } of its store build",
        )
        app.delete()
    }

    /** The order in `plugins` is the one in which the compiler would run them. */
    @Test
    fun `an app can apply the serialization plugin after Overdub`() {
        val overdub = """id("at.quickme.overdub") version "${app.version}""""
        app.write(
            "build.gradle.kts",
            build("1.10.2")
                .replace(overdub, "$overdub\nkotlin(\"plugin.serialization\") version \"2.5.0\"")
                .replace("allWarningsAsErrors = true", "")
                .replace(
                    "sourceSets.commonMain.dependencies {",
                    "sourceSets.commonMain.dependencies {\nimplementation(\"org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0\")",
                ),
        )
        app.write(
            "src/commonMain/kotlin/Size.kt",
            """
            @kotlinx.serialization.Serializable
            class Size(val width: Int) { init { require(width > 0) } }
            """,
        )
        app.run("compileKotlinDesktop")
        app.delete()
    }

    @Test
    fun `store build, update and update with another library`() {
        app.write(
            "gradle.properties",
            "org.gradle.jvmargs=-Xmx1g\norg.gradle.configuration-cache=true\n",
        )
        app.write("build.gradle.kts", build("1.10.2"))
        app.write("src/commonMain/kotlin/App.kt", code("\"count \" + count"))
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        app.write(
            "src/desktopMain/kotlin/Optional.kt",
            "fun optionalLog() = org.slf4j.LoggerFactory.getILoggerFactory()",
        )

        val library =
            File(AssertionFailedError::class.java.protectionDomain.codeSource.location.toURI())
        library.copyTo(File(dir, "libs/plain.jar"))
        app.write(
            "src/desktopMain/kotlin/Plain.kt",
            "fun plainFile() = org.opentest4j.AssertionFailedError().isActualDefined",
        )

        app.run("compileKotlinDesktop", "classpath")
        val release = File(dir, "overdub/1.0")
        assertFalse(release.exists(), "only overdubRelease keeps a build")
        app.run("overdubRelease")
        assertTrue(File(release, "desktop.manifest").length() > 0)
        assertContains(
            File(release, "desktop.libraries").readText(),
            "kotlinx-coroutines-core-jvm:1.10.2",
        )
        val manifest = File(release, "desktop.manifest").readText()
        assertContains(manifest, "call:kotlinx.coroutines/BuildersKt/async(")
        assertFalse(
            Regex("(?m)^N\\t.*(org\\.slf4j|optionalLog\\()").containsMatchIn(manifest),
            "the app is only compiled against this library, so updates must not call it",
        )
        assertContains(manifest, "call:org.opentest4j.AssertionFailedError.isActualDefined(")
        assertContains(manifest, "plainFile()")
        val installed = File(dir, CLASSES)

        // another library makes another build, even if the app does not use it
        write(File(dir, "libs/unused.jar"))
        app.write(
            "build.gradle.kts",
            build("1.10.2", """implementation(files("libs/unused.jar"))"""),
        )
        assertContains(
            app.runner("overdubRelease").buildAndFail().output,
            "belongs to another build of 1.0",
        )
        app.write("build.gradle.kts", build("1.10.2"))
        app.run("compileKotlinDesktop")

        Rollback(app, "desktop", command(installed)) { body ->
                app.write("src/commonMain/kotlin/App.kt", code("\"count \" + count", body))
            }
            .check("count 1")

        app.write("src/commonMain/kotlin/App.kt", code("\"now \" + (count + 1)"))
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        val patch = File(dir, "build/overdub/patch/desktop/update.ovd")
        assertTrue(patch.exists())
        assertEquals("count 1", start(installed))
        assertEquals("now 2", start(installed, patch.path))

        app.run("overdubUpdateDesktop", "-Poverdub.mode=dev")
        assertEquals("now 2", start(installed, "build/overdub/dev/desktop/update.ovd"))

        // another build of the same version must not replace what is in the store
        val other = app.runner("overdubRelease").buildAndFail().output
        assertContains(other, "belongs to another build of 1.0")

        // every mode leaves alone what the others wrote, although all use the same compile task
        for (mode in listOf("patch", "dev", "patch")) {
            app.run("overdubUpdateDesktop", "-Poverdub.mode=$mode")
            assertEquals("now 2", start(installed), "the running app after an update build")
        }
        app.run("compileKotlinDesktop")
        assertTrue(patch.exists(), "an update after a normal build")

        app.write("build.gradle.kts", build("1.11.0"))
        val refused =
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output
        assertContains(refused, "libraries changed since the store build")
        assertContains(refused, "kotlinx-coroutines-core-jvm: 1.10.2 -> 1.11.0")
        app.delete()
    }

    @Test
    fun `a change in another module is refused`() {
        app.write("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
        app.write("libs/readme.txt", "")
        write(File(dir, "libs/plain.jar"))
        app.append("settings.gradle.kts", "include(\":core\", \":data\")\n")
        val module = "plugins { kotlin(\"multiplatform\") }\nkotlin { jvm(\"desktop\") }\n"
        app.write("data/build.gradle.kts", module)
        // nothing that the app is compiled against
        fun core(gson: String) =
            app.write(
                "core/build.gradle.kts",
                module +
                    """
                    kotlin { sourceSets {
                        commonMain { dependencies { implementation(project(":data")) } }
                        named("desktopMain") {
                            dependencies { implementation("com.google.code.gson:gson:$gson") }
                        }
                    } }
                    """,
            )
        core(gson = "2.11.0")
        fun currency(name: String) =
            app.write("data/src/commonMain/kotlin/Data.kt", "fun currency() = \"$name\"")
        currency("$")
        app.write("build.gradle.kts", build("1.11.0", """implementation(project(":core"))"""))
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        fun price(text: String) =
            app.write("core/src/commonMain/kotlin/Core.kt", "fun price(cents: Int) = $text")
        price("currency() + cents")
        app.write("src/commonMain/kotlin/App.kt", code("\"count \" + count"))
        app.write("src/desktopMain/kotlin/Price.kt", "fun tea() = price(350)")
        app.run("overdubRelease")

        app.write("src/commonMain/kotlin/App.kt", code("\"now \" + count"))
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")

        // the same signature, so nothing in the app's own module changes
        price("\"\" + cents / 100.0 + \" EUR\"")
        val refused =
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output
        assertContains(refused, "libraries changed since the store build")
        assertContains(refused, "project ':core' has other code")
        assertContains(
            app.runner("overdubRelease").buildAndFail().output,
            "belongs to another build of 1.0",
        )

        price("currency() + cents")
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")

        // what the app is compiled against does not have to contain it
        app.write("data/src/commonMain/resources/names.txt", "new")
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':data' has other code",
        )
        File(dir, "data/src/commonMain/resources/names.txt").delete()
        app.write("core/src/commonMain/resources/names.txt", "new")
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':core' has other code",
        )
        File(dir, "core/src/commonMain/resources/names.txt").delete()

        currency("EUR ")
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':data' has other code",
        )
        currency("$")
        core(gson = "2.12.1")
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "com.google.code.gson:gson: 2.11.0 -> 2.12.1",
        )
        app.delete()
    }

    @Test
    fun `an included build counts by its content and not by its folder`() {
        app.write("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
        app.write("libs/readme.txt", "")
        write(File(dir, "libs/plain.jar"))
        val libraries = """implementation(project(":core")); implementation("test:lib:1")"""
        app.write("build.gradle.kts", build("1.11.0", libraries))
        app.write(
            "core/build.gradle.kts",
            "plugins { kotlin(\"multiplatform\") }\nkotlin { jvm(\"desktop\") }\n",
        )
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        app.write("src/commonMain/kotlin/App.kt", code("\"count \" + count"))
        val original = File(dir, "settings.gradle.kts").readText()
        val settings = "$original\ninclude(\":core\")"
        val repositories = original.substringBefore("rootProject")
        app.write(
            "first/settings.gradle.kts",
            repositories + "rootProject.name = \"lib\"\ninclude(\":core\")",
        )
        app.write(
            "first/build.gradle.kts",
            """
            plugins { kotlin("jvm") version "2.5.0" }
            group = "test"
            version = "1"
            dependencies { implementation(project(":core")) }
            """,
        )
        // The app has a module of this name too, and is not compiled against this one.
        app.write("first/core/build.gradle.kts", "plugins { kotlin(\"jvm\") }\ngroup = \"test\"")
        app.write("first/core/src/main/kotlin/Tax.kt", "fun tax() = 1")
        app.write("first/src/main/kotlin/Lib.kt", "fun lib() = 1")
        app.write("first/src/main/resources/names.txt", "a")
        app.write("settings.gradle.kts", settings + "\nincludeBuild(\"first\")\n")
        app.run("overdubRelease")

        assertTrue(File(dir, "first").renameTo(File(dir, "second")))
        app.write("settings.gradle.kts", settings + "\nincludeBuild(\"second\")\n")
        app.run("overdubRelease") // refuses another build

        app.write("second/src/main/resources/names.txt", "b")
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':lib' has other code",
        )
        app.write("second/src/main/resources/names.txt", "a")
        app.write("second/core/src/main/kotlin/Tax.kt", "fun tax() = 2")
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':core' has other code",
        )
        app.delete()
    }

    /** It is a library for this app, and can start another one. */
    @Test
    fun `an included build with the plugin does not stop updates`() {
        app.write("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
        app.write("libs/readme.txt", "")
        write(File(dir, "libs/plain.jar"))
        val settings = File(dir, "settings.gradle.kts").readText()
        app.write(
            "lib/settings.gradle.kts",
            settings.substringBefore("rootProject") + "rootProject.name = \"lib\"",
        )
        app.write(
            "lib/build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                id("at.quickme.overdub") version "${app.version}"
            }
            group = "test"
            version = "1"
            kotlin {
                jvm("desktop")
                sourceSets.commonMain.dependencies {
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                }
            }
            """,
        )
        fun lib(text: String) =
            app.write("lib/src/commonMain/kotlin/Lib.kt", "fun lib() = \"$text\"")
        lib("a")
        fun include(folder: String) =
            app.write("settings.gradle.kts", settings + "\nincludeBuild(\"$folder\")\n")
        include("lib")
        app.write("build.gradle.kts", build("1.11.0", """implementation("test:lib:1")"""))
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        app.write("src/commonMain/kotlin/App.kt", code("lib() + count"))
        app.run("overdubRelease", "classpath")
        val installed = File(dir, "installed")
        File(dir, CLASSES).copyRecursively(installed)
        assertEquals("a1", start(installed))

        app.write("src/commonMain/kotlin/App.kt", code("lib() + \"!\" + count"))
        // The folder can have another name on another machine.
        assertTrue(File(dir, "lib").renameTo(File(dir, "other")))
        include("other")
        app.run("overdubUpdate", "-Poverdub.mode=patch", "--configuration-cache")
        assertTrue(File(dir, "other").renameTo(File(dir, "lib")))
        include("lib")
        // The functions of both are counted from zero.
        assertEquals("a!1", start(installed, "build/overdub/patch/desktop/update.ovd"))
        lib("b")
        assertContains(
            app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':lib' has other code",
        )

        app.append("lib/build.gradle.kts", "\noverdub { release = \"7\" }\n")
        assertContains(
            app.runner("overdubRelease", "-Poverdub.release=2").buildAndFail().output,
            "':' and ':lib' both have overdub { release",
        )
        // It is still an app of its own.
        app.run(":lib:overdubRelease")
        lib("c")
        app.run(":lib:overdubUpdate", "-Poverdub.mode=patch")
        assertTrue(File(dir, "lib/build/overdub/patch/desktop/update.ovd").exists())
        app.delete()
    }

    /** A module for Android offers its classes in many forms, unlike one for the desktop. */
    @Test
    @EnabledIfEnvironmentVariable(named = "ANDROID_HOME", matches = ".+")
    fun `an Android app with a second module`() {
        app.write("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
        app.append("settings.gradle.kts", "include(\":core\")\n")
        fun module(name: String, plugins: String) =
            """
            plugins {
                $plugins
            }
            kotlin { android {
                namespace = "test.$name"
                compileSdk { version = release(37) { minorApiLevel = 1 } }
                minSdk = 26
            } }
            """
        val android = "com.android.kotlin.multiplatform.library"
        app.write(
            "core/build.gradle.kts",
            module("core", "kotlin(\"multiplatform\"); id(\"$android\")"),
        )
        val plugins =
            """
                kotlin("multiplatform") version "2.5.0"
                id("$android") version "9.5.3"
                id("at.quickme.overdub") version "${app.version}"
            """
        app.write(
            "build.gradle.kts",
            module("app", plugins) +
                """
                overdub { release = "1.0" }
                kotlin { sourceSets.commonMain.dependencies {
                    implementation(project(":core"))
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                } }
                """,
        )
        fun price(text: String) =
            app.write("core/src/commonMain/kotlin/Core.kt", "fun price() = \"$text\"")
        fun files(name: String) {
            app.write("core/src/commonMain/resources/plain.txt", name)
            app.write("core/src/androidMain/assets/a.txt", name)
            app.write("core/src/androidMain/jniLibs/arm64-v8a/liba.so", name)
            val text = "<resources><string name=\"a\">$name</string></resources>"
            app.write("core/src/androidMain/res/values/names.xml", text)
            val permission = "<uses-permission android:name=\"test.$name\" />"
            val schema = "http://schemas.android.com/apk/res/android"
            app.write(
                "core/src/androidMain/AndroidManifest.xml",
                "<manifest xmlns:android=\"$schema\">$permission</manifest>",
            )
        }
        files("a")
        app.append(
            "core/build.gradle.kts",
            "kotlin { android { androidResources { enable = true } } }",
        )
        price("3 EUR")
        app.write("src/commonMain/kotlin/App.kt", "fun tea() = \"tea \" + price()")
        app.run("overdubReleaseAndroid")
        assertContains(
            File(dir, "overdub/1.0/android.libraries").readText(),
            Regex("project ':core' sha256:[0-9a-f]{64}"),
        )

        app.write("src/commonMain/kotlin/App.kt", "fun tea() = \"green tea \" + price()")
        app.run("overdubUpdateAndroid", "-Poverdub.mode=patch")
        assertTrue(File(dir, "build/overdub/patch/android/update.ovd").exists())

        files("b")
        val refused =
            app.runner("overdubUpdateAndroid", "-Poverdub.mode=patch").buildAndFail().output
        for (part in listOf("java-res", "res", "assets", "jni", "manifest")) assertContains(
            refused,
            "android-$part of project ':core' has other content",
        )
        files("a")
        app.run("overdubUpdateAndroid", "-Poverdub.mode=patch")

        price("4 EUR")
        assertContains(
            app.runner("overdubUpdateAndroid", "-Poverdub.mode=patch").buildAndFail().output,
            "project ':core' has other code",
        )
        app.delete()
    }

    @Test
    fun `library changes are listed by name`() {
        assertEquals(
            listOf(
                "a:x: 1 -> 2",
                "a:y:1 was removed",
                "a:z:3 is new",
                "plain.jar was removed",
                "project ':core' has other code",
                "project ':new' is new",
            ),
            libraryChanges(
                listOf("a:x:1", "a:y:1", "plain.jar sha256:a", "project ':core' sha256:a") +
                    "project ':same' sha256:a",
                listOf("a:x:2", "a:z:3", "project ':core' sha256:b", "project ':new' sha256:a") +
                    "project ':same' sha256:a",
            ),
        )
    }

    @Test
    fun `a library with the same version but other content counts as changed`() {
        fun line(version: Int, content: String): List<String> {
            // Its digest is kept for as long as the length and the time of the file are the same.
            val file = File(dir, "$content.aar")
            ZipOutputStream(file.outputStream()).use {
                it.putNextEntry(ZipEntry("assets/words.txt"))
                it.write(content.encodeToByteArray())
            }
            return linesOf(listOf(Library("a:x:$version", null, null, file)))
        }
        assertEquals(emptyList(), libraryChanges(line(1, "one"), line(1, "one")))
        assertEquals(
            listOf("a:x has other content"),
            libraryChanges(line(1, "one"), line(1, "two")),
        )
        assertEquals(listOf("a:x: 1 -> 2"), libraryChanges(line(1, "one"), line(2, "one")))
    }

    @Test
    fun `the digest of a library says what is in it, not when and where it was built`() {
        fun jar(name: String, time: Long, vararg entries: Pair<String, String>): File {
            val file = File(dir, name)
            JarOutputStream(file.outputStream()).use { out ->
                for ((path, text) in entries) {
                    out.putNextEntry(ZipEntry(path).also { it.time = time })
                    out.write(text.toByteArray())
                }
            }
            return file
        }
        val code = "default/ir/bodies.knb" to "code"
        val first = jar("a.klib", 0, code, "default/ir/files.knf" to "/home/a/Core.kt")
        val again = jar("b.klib", 9_000_000, "default/ir/files.knf" to "/tmp/Core.kt", code)
        val other = jar("c.klib", 0, "default/ir/bodies.knb" to "other")
        assertEquals(digestOf(first), digestOf(again))
        assertNotEquals(digestOf(first), digestOf(other))
        // Compose packs the resources of a module this way.
        val resources = listOf(0L, 9_000_000L).map { jar("$it.zip", it, "files/a.txt" to "a") }
        assertEquals(digestOf(resources[0]), digestOf(resources[1]))
        val classes = File(dir, "classes/default/ir").apply { mkdirs() }
        File(classes, "bodies.knb").writeText("code")
        assertEquals(digestOf(first), digestOf(File(dir, "classes")))
        app.delete()
    }

    @Test
    fun `every byte of a resource counts, also if it is called ZIP`() {
        fun line(name: String, content: ByteArray): String {
            val file = File(dir, name).apply { writeBytes(content) }
            return linesOf(listOf(Library("file 'src/$name'", file))).single()
        }
        for (name in listOf("data.zip", "data.jar", "data.txt")) assertNotEquals(
            line(name, "a format of its own".encodeToByteArray()),
            line(name, "a format of its own!".encodeToByteArray()),
        )
        val zip = File(dir, "data.zip").also(::write).readBytes()
        val encrypted = zip.copyOf().also { it[6] = (it[6].toInt() or 1).toByte() }
        assertNotEquals(line("data.zip", zip), line("data.zip", encrypted))
        // Git may have changed the line ends
        assertEquals(
            line("A.java", "class A {\n}\n".encodeToByteArray()),
            line("A.java", "class A {\r\n}\r\n".encodeToByteArray()),
        )
        app.delete()
    }

    private fun start(classes: File, vararg arguments: String): String =
        command(classes).let { app.output(it.first(), *it.drop(1).toTypedArray(), *arguments) }

    private fun command(classes: File): List<String> {
        val classpath =
            classes.path + File.pathSeparator + File(dir, "build/classpath.txt").readText()
        return listOf(File(System.getProperty("java.home"), "bin/java").path, "-cp", classpath) +
            "MainKt"
    }

    /** A library without anything in it. */
    private fun write(jar: File) =
        JarOutputStream(jar.outputStream()).use { it.putNextEntry(ZipEntry("nothing.txt")) }

    private fun build(coroutines: String, library: String = "", kotlin: String = "2.5.0") =
        """
        plugins {
            kotlin("multiplatform") version "$kotlin"
            kotlin("plugin.compose") version "$kotlin"
            id("at.quickme.overdub") version "${app.version}"
        }
        overdub { release = "1.0" }
        kotlin {
            // what Overdub adds must not cause a warning
            compilerOptions { allWarningsAsErrors = true }
            jvm("desktop")
            sourceSets.commonMain.dependencies {
                implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core") { version { strictly("$coroutines") } }
            }
            sourceSets.named("desktopMain") {
                dependencies {
                    compileOnly("org.slf4j:slf4j-api:2.0.17")
                    implementation(files("libs/plain.jar"))
                    $library
                }
            }
        }
        tasks.register("classpath") {
            val file = layout.buildDirectory.file("classpath.txt")
            val files = files(configurations.named("desktopRuntimeClasspath"))
            inputs.files(files)
            outputs.file(file)
            doLast { file.get().asFile.writeText(files.asPath) }
        }
        """

    private fun code(text: String, body: String = "") =
        """
        import androidx.compose.runtime.Composable

        val count = 1
        fun text(): String = $text
        fun changing(): String { ${if (body.isEmpty()) "return text()" else body} }
        @Composable fun App(show: (String) -> Unit) { show(text()) }
        """

    private companion object {
        const val CLASSES = "build/classes/kotlin/desktop/main"
        const val MAIN =
            """
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import java.io.File

            ${Rollback.MAIN}
            @OptIn(at.quickme.overdub.OverdubInternalApi::class)
            fun main(arguments: Array<String>) {
                if (arguments.size == 2) return withUpdates(arguments[0], arguments[1], ::changing)
                arguments.firstOrNull()?.let { Overdub.install(Overdub.parse(File(it).readBytes(), OverdubApp)) }
                println(text())
            }
            """
    }
}
