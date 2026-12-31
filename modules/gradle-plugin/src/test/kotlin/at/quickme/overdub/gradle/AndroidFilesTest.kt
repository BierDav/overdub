package at.quickme.overdub.gradle

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/** Overdub finds everything that a module puts into an app for Android, or says that it cannot. */
@EnabledIfEnvironmentVariable(named = "ANDROID_HOME", matches = ".+")
class AndroidFilesTest {
    private val app = TestApp()

    @Test
    fun `files in folders of its own and generated ones refuse an update`() {
        app.write("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
        app.write("build.gradle.kts", module("com.android.kotlin.multiplatform.library", BUILD))
        app.write("src/main/AndroidManifest.xml", "<manifest />")
        app.write("src/commonMain/kotlin/App.kt", "fun tea() = \"tea\"")
        val files =
            mapOf(
                "src/main/res/values/names.xml" to ::names,
                "src/androidMain/res/values/more.xml" to ::more,
                "src/main/assets/a.txt" to { it },
                "native/arm64-v8a/liba.so" to { it },
                "src/androidMain/rules/keep.txt" to { "-keep class $it" },
                "rules.pro" to { "-keep class $it" },
                "generated.txt" to { it },
            )
        for ((path, text) in files) app.write(path, text("a"))
        app.run("overdubReleaseAndroid")

        app.write("src/commonMain/kotlin/App.kt", "fun tea() = \"green tea\"")
        app.run("overdubUpdateAndroid", "-Poverdub.mode=patch")
        assertTrue(File(app.dir, "build/overdub/patch/android/update.ovd").exists())

        for ((path, text) in files) app.write(path, text("b"))
        val refused =
            app.runner("overdubUpdateAndroid", "-Poverdub.mode=patch").buildAndFail().output
        for (path in
            files.keys - "generated.txt" + "build/names/values/generated.xml") assertContains(
            refused,
            path,
        )
        app.delete()
    }

    @Test
    fun `a module that Overdub cannot update says so`() {
        app.write("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
        app.append("settings.gradle.kts", "include(\":desktop\")")
        val overdub = "id(\"at.quickme.overdub\")"
        app.write("build.gradle.kts", module("com.android.library", "", kotlin = "android"))
        app.write("desktop/build.gradle.kts", "plugins { kotlin(\"jvm\"); $overdub }")
        for (path in listOf(":", ":desktop")) assertContains(
            app.runner("${path.removeSuffix(":")}:help").buildAndFail().output,
            "Overdub cannot update the code of ",
        )
        app.run(":help", "-Poverdub.mode=off")
        // A folder without any code gets the plugin from `subprojects { … }`.
        app.write(
            "build.gradle.kts",
            "plugins { kotlin(\"jvm\") version \"2.5.0\"; $overdub version \"${app.version}\" apply false }",
        )
        app.write("desktop/build.gradle.kts", "plugins { $overdub }")
        assertContains(
            app.runner(":desktop:help").build().output,
            "Overdub cannot update the code of :desktop",
        )
        app.delete()
    }

    private fun names(name: String) = "<resources><string name=\"a\">$name</string></resources>"

    private fun more(name: String) = "<resources><string name=\"b\">$name</string></resources>"

    private fun module(plugin: String, more: String, kotlin: String = "kotlin { android") =
        """
        plugins {
            kotlin("multiplatform") version "2.5.0"${if (more == "") " apply false" else ""}
            id("$plugin") version "9.5.3"
            id("at.quickme.overdub") version "${app.version}"
        }
        $kotlin {
            namespace = "test.app"
            compileSdk { version = release(37) { minorApiLevel = 1 } }
            ${if (more == "") "defaultConfig { minSdk = 26 } }" else "minSdk = 26\n$more"}
        """

    private companion object {
        const val BUILD =
            """
                androidResources { enable = true }
                optimization { consumerKeepRules.file("rules.pro") }
            } }
            overdub { release = "1.0" }
            abstract class Names : DefaultTask() {
                @get:InputFile abstract val text: RegularFileProperty
                @get:OutputDirectory abstract val folder: DirectoryProperty
                @TaskAction fun write() {
                    val name = text.get().asFile.readText()
                    folder.get().file("values").asFile.mkdirs()
                    folder.get().file("values/generated.xml").asFile
                        .writeText("<resources><string name=\"c\">" + name + "</string></resources>")
                }
            }
            val names = tasks.register<Names>("names") {
                text = file("generated.txt")
                folder = layout.buildDirectory.dir("names")
            }
            androidComponents { onVariants {
                it.sources.res!!.addStaticSourceDirectory("src/main/res")
                it.sources.res!!.addGeneratedSourceDirectory(names, Names::folder)
                it.sources.assets!!.addStaticSourceDirectory("src/main/assets")
                it.sources.jniLibs!!.addStaticSourceDirectory("native")
                it.sources.keepRules!!.addStaticSourceDirectory("src/androidMain/rules")
            } }
            """
    }
}
