package at.quickme.overdub.gradle

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

/**
 * An app with images, fonts and files of Compose gets updates. It draws what it shows without a
 * window and prints the colours, so this sees what a user would.
 */
class ResourcesTest {
    private val app = TestApp()
    private val installed = File(app.dir, "build/installed")
    private var resources = RESOURCES

    @Test
    fun `an update brings new and changed images, fonts and files`() {
        store()
        assertEquals(SHIPPED, start("-"))

        change()
        val first = update("first")
        assertEquals(
            listOf(
                "drawable-de/photo.png",
                "drawable-de/tongue.png",
                "drawable-xhdpi/dense.png",
                "drawable/added.png",
                "drawable/photo.png",
                "drawable/shape.xml",
                "drawable/sign.svg",
                "files/deep/rates.json",
                "font/added.ttf",
                "font/block.ttf",
            ),
            filesIn(first),
        )
        assertEquals(CHANGED, start(first))
        assertContains(start(first, screen = "2 en"), "dense yellow, tongue red")
        assertContains(start(first, screen = "1 de"), "dense red, tongue yellow")
        assertContains(start(first, screen = "1 de"), "photo blue blue")
        assertContains(start("-", screen = "1 de"), "photo red red")
        assertContains(start("-", screen = "2 de"), "dense blue, tongue blue")

        // another update of the same image, and the way back, all in one process
        photo("photo", Color.GREEN)
        photo("added", Color.BLUE)
        val second = update("second")
        assertEquals(
            listOf(
                SHIPPED,
                CHANGED,
                CHANGED.replace("photo cyan cyan", "photo green green")
                    .replace("bytes cyan", "bytes green")
                    .replace("added magenta", "added blue"),
                CHANGED,
                SHIPPED,
            ),
            start("-", first, second, first, "-").lines(),
        )

        // every function interpreted, with the full swap
        change()
        app.append("gradle.properties", "overdub.full=true")
        val full = update("full")
        assertEquals(listOf(CHANGED, SHIPPED), start(full, "-").lines())
        app.delete()
    }

    @Test
    fun `only a file changes, and what cannot be right is refused`() {
        store()
        val before = "file one"
        assertContains(start("-"), before)
        assertContains(app.run("overdubUpdateDesktop", "-Poverdub.mode=patch").output, "SUCCESSFUL")
        assertEquals(emptyList(), filesIn(copy("nothing")))

        app.write("$RESOURCES/files/deep/rates.json", "two")
        val update = update("file")
        assertEquals(listOf("files/deep/rates.json"), filesIn(update))
        assertContains(start(update), "photo red red")
        assertContains(start(update), "file two")

        // the new version would not find a file that is gone, although the installed app has it
        val rates = File(app.dir, "$RESOURCES/files/deep/rates.json")
        rates.delete()
        val without = update("without")
        assertEquals(listOf("files/deep/rates.json"), filesIn(without))
        assertContains(start("-", update, without, "-"), "file missing")
        rates.writeText("two")

        // a player or a web view opens the file of the installed app
        app.write("src/commonMain/kotlin/Added.kt", added("null") + ADDRESS)
        val refused = refuse()
        assertContains(refused, "file files/deep/rates.json changed or is new, but Added.kt:")
        assertContains(refused, "asks for an address with getUri")
        assertFalse(File(app.dir, UPDATE).exists(), "a refused update must not leave a file behind")
        app.write(
            "src/commonMain/kotlin/Added.kt",
            added("null") + ADDRESS.replace(".json", ".mp4"),
        )
        assertContains(filesIn(update("other address")), "files/deep/rates.json")
        // which of two source sets wins is only known to Gradle
        app.write("src/commonMain/kotlin/Added.kt", added("null"))
        app.write("src/desktopMain/composeResources/files/deep/rates.json", "three")
        val twice = refuse()
        assertContains(
            twice,
            "file files/deep/rates.json changed or is new. This patch cannot carry it",
        )
        assertContains(twice, "it is in several source sets")
        app.delete()
    }

    /** `:app` gets the library of Compose only through `:ui`, which has all of the files. */
    @Test
    fun `files of another module arrive there and in the module that uses them`() {
        writeModules(BUILD, "jvm(\"desktop\")")
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        app.write("src/desktopMain/kotlin/Show.kt", SHOW)
        app.run("overdubRelease", "installApp")
        val shipped = "photo red red, shape green green, sign blue"
        assertContains(start("-"), shipped)
        assertContains(start("-"), "font full, file one hello, bytes red 720")

        photo("photo", Color.CYAN)
        val image = update("image")
        assertEquals(listOf("drawable/photo.png"), filesIn(image))
        assertContains(start(image), "photo cyan cyan, shape green green, sign blue")

        font("block", "right.ttf")
        app.write("$resources/values/strings.xml", strings("bye"))
        app.write("$resources/files/deep/rates.json", "two")
        val all = update("all")
        assertEquals(
            listOf("drawable/photo.png", "files/deep/rates.json", "font/block.ttf"),
            filesIn(all),
        )
        val (before, during, after) = start("-", all, "-").lines()
        assertEquals(before, after)
        assertContains(before, shipped)
        assertContains(during, "font right, file two bye, bytes cyan 748")

        app.write("src/commonMain/kotlin/Added.kt", added("null") + ADDRESS)
        assertContains(
            refuse(),
            "file files/deep/rates.json of the module ':ui' changed or is new, but Added.kt:",
        )
        app.delete()
    }

    @Test
    @Tag("apple-resources")
    @EnabledOnOs(OS.MAC)
    fun `an executable shows the files of another module`() {
        writeModules(MAC_BUILD, "macosArm64()")
        app.write("src/macosMain/kotlin/Main.kt", MAC_MAIN)
        app.write("src/macosMain/kotlin/Show.kt", SHOW)
        app.run("linkDebugExecutableMacosArm64", "overdubRelease")
        File(app.dir, "build/bin/macosArm64/debugExecutable/app.kexe")
            .copyTo(File(installed, "app.kexe"))
            .setExecutable(true)
        File(app.dir, resources).copyRecursively(File(installed, RESOURCES))
        photo("photo", Color.CYAN)
        font("block", "right.ttf")
        app.run("overdubUpdateMacosArm64", "-Poverdub.mode=patch")
        val update = File(app.dir, UPDATE.replace("desktop", "macosArm64")).path
        val program = listOf(File(installed, "app.kexe").path)
        val (before, during, after) = start(program, "1", "-", update, "-").lines()
        assertEquals(before, after)
        assertContains(before, "photo red red")
        assertContains(during, "photo cyan cyan")
        assertContains(during, "font right")
        app.delete()
    }

    /** The reader for macOS is another one than on the JVM, and like the one for iOS. */
    @Test
    @Tag("apple-resources")
    @EnabledOnOs(OS.MAC)
    fun `an executable shows new and changed images, fonts and files`() {
        write(MAC_BUILD)
        app.write("src/macosMain/kotlin/Main.kt", MAC_MAIN)
        app.write("src/macosMain/kotlin/Show.kt", SHOW)
        app.run("linkDebugExecutableMacosArm64", "overdubRelease")
        File(app.dir, "build/bin/macosArm64/debugExecutable/app.kexe")
            .copyTo(File(installed, "app.kexe"))
            .setExecutable(true)
        // an executable without a bundle finds its files from where it is started
        File(app.dir, RESOURCES).copyRecursively(File(installed, RESOURCES))
        val program = listOf(File(installed, "app.kexe").path)
        assertEquals(SHIPPED, start(program, "1", "-"))

        change()
        app.run("overdubUpdateMacosArm64", "-Poverdub.mode=patch")
        val update = File(app.dir, UPDATE.replace("desktop", "macosArm64")).path
        assertEquals(
            listOf(SHIPPED, CHANGED, SHIPPED),
            start(program, "1", "-", update, "-").lines(),
        )
        assertContains(start(program, "2", update), "dense yellow")
        app.delete()
    }

    /**
     * Nothing here can start it, but Compose for Android is another one and reads fonts its own
     * way.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "ANDROID_HOME", matches = ".+")
    fun `an Android app takes images and fonts`() {
        write(ANDROID_BUILD)
        app.run("overdubReleaseAndroid")
        val manifest = File(app.dir, "overdub/1.0/android.manifest").readLines()
        assertContains(manifest, "T\tfiles", "a function of Compose is missing")
        assertContains(manifest, "T\tfontFiles")
        assertContains(manifest.filter { it.startsWith("U\t") }.toString(), "font/block.ttf")
        val template =
            File(app.dir, "build")
                .walk()
                .first { it.name == "ResourceFilesKt.class" }
                .readBytes()
                .decodeToString()
        assertContains(template, "FontFileKt", message = "a font has to come from a file")
        assertContains(template, "androidx/compose/ui/text/font/AndroidFontKt")

        change()
        app.run("overdubUpdateAndroid", "-Poverdub.mode=patch")
        val files = filesIn(File(app.dir, UPDATE.replace("desktop", "android")).path)
        assertContains(files, "font/block.ttf")
        assertContains(files, "drawable/photo.png")
        app.delete()
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ANDROID_HOME", matches = ".+")
    fun `an Android app takes images and fonts of another module`() {
        val android = "com.android.kotlin.multiplatform.library"
        val target = ANDROID_BUILD.substringAfter("kotlin {\n").substringBefore("sourceSets")
        writeModules(ANDROID_BUILD, target.replace("test.app", "test.ui"))
        val build = File(app.dir, "ui/build.gradle.kts")
        build.writeText(
            build
                .readText()
                .replaceFirst("plugins {", "plugins {\n                id(\"$android\")")
        )
        app.run("overdubReleaseAndroid")
        for (module in listOf("", "ui/")) {
            val manifest = File(app.dir, "overdub/1.0/${module}android.manifest").readLines()
            assertContains(manifest, "T\tfiles", "'$module' does not ask the update for images")
            assertContains(manifest, "T\tfontFiles")
        }

        photo("photo", Color.CYAN)
        font("block", "right.ttf")
        app.run("overdubUpdateAndroid", "-Poverdub.mode=patch")
        assertEquals(
            listOf("drawable/photo.png", "font/block.ttf"),
            filesIn(File(app.dir, UPDATE.replace("desktop", "android")).path),
        )
        app.delete()
    }

    /** For iOS and macOS, Kotlin also shows what the other module has with `implementation`. */
    @Test
    fun `a module that cannot see the library of Compose does not need it`() {
        // its name comes first, so that Gradle also asks it first
        val targets = "macosArm64(\"arm\")\n                jvm(\"desktop\")"
        writeModules(BUILD.replace("jvm(\"desktop\")", targets), targets)
        val build = File(app.dir, "ui/build.gradle.kts")
        build.writeText(build.readText().replace("api(", "implementation("))
        app.write("src/commonMain/kotlin/App.kt", "fun app(): String = \"\"")
        File(app.dir, "src/commonMain/kotlin/Added.kt").delete()
        app.run("compileKotlinDesktop")
        app.delete()
    }

    /** The app that is in the store. */
    private fun store() {
        write(BUILD)
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
        app.write("src/desktopMain/kotlin/Show.kt", SHOW)
        app.run("overdubRelease", "installApp")
    }

    private fun write(build: String, files: Boolean = true) {
        app.write(
            "gradle.properties",
            "org.gradle.jvmargs=-Xmx3g\norg.gradle.configuration-cache=true\n" +
                "org.jetbrains.compose.experimental.macos.enabled=true\n",
        )
        app.write("build.gradle.kts", build.replace("VERSION", app.version))
        if (!files) return
        app.write("src/commonMain/kotlin/App.kt", APP)
        app.write("src/commonMain/kotlin/Added.kt", added("null"))
        photo("photo", Color.RED)
        photo("dense", Color.RED, "-mdpi")
        photo("dense", Color.BLUE, "-xhdpi")
        photo("tongue", Color.RED)
        photo("tongue", Color.BLUE, "-de")
        app.write("$resources/drawable/shape.xml", shape("#00FF00"))
        app.write("$resources/drawable/sign.svg", sign("#0000FF"))
        font("block", "full.ttf")
        app.write("$resources/files/deep/rates.json", "one")
        app.write("$resources/files/clip.mp4", "a film")
    }

    /** `:ui` has the files and shows one of the images itself, `:app` shows the others. */
    private fun writeModules(build: String, target: String) {
        resources = "ui/$RESOURCES"
        app.append("settings.gradle.kts", "include(\":ui\")")
        write(build.replace(LIBRARIES, "implementation(project(\":ui\"))"))
        app.write("$resources/values/strings.xml", strings("hello"))
        app.write("ui/build.gradle.kts", UI_BUILD.replace("TARGET", target))
        app.write(
            "ui/src/commonMain/kotlin/Logo.kt",
            """
            import androidx.compose.runtime.Composable
            import androidx.compose.ui.graphics.painter.BitmapPainter
            import androidx.compose.ui.graphics.painter.Painter
            import app.generated.resources.*
            import org.jetbrains.compose.resources.imageResource

            @Composable public fun logo(): Painter = BitmapPainter(imageResource(Res.drawable.photo))
            """,
        )
        app.write(
            "src/commonMain/kotlin/App.kt",
            APP.replace("BitmapPainter(imageResource(Res.drawable.photo))", "logo()")
                .replace(
                    "Res.readBytes(\"files/deep/rates.json\").decodeToString()",
                    "Res.readBytes(\"files/deep/rates.json\").decodeToString() + \" \" + " +
                        "getString(Res.string.title)",
                ),
        )
    }

    private fun strings(title: String) =
        "<resources><string name=\"title\">$title</string></resources>"

    private fun change() {
        // what native code shows without a change of its own
        photo("photo", Color.CYAN)
        app.write("$resources/drawable/shape.xml", shape("#FFFF00"))
        app.write("$resources/drawable/sign.svg", sign("#FF00FF"))
        photo("dense", Color.YELLOW, "-xhdpi")
        photo("tongue", Color.YELLOW, "-de")
        photo("photo", Color.BLUE, "-de") // the first one for a language
        font("block", "right.ttf")
        app.write("$resources/files/deep/rates.json", "two")
        // and changed functions with a new image and a new font
        photo("added", Color.MAGENTA)
        font("added", "full.ttf")
        app.write(
            "src/commonMain/kotlin/Added.kt",
            added("painterResource(Res.drawable.added)", "Font(Res.font.added)"),
        )
    }

    private fun refuse() =
        app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail().output

    private fun update(name: String): String {
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        return copy(name)
    }

    private fun copy(name: String): String =
        File(app.dir, UPDATE).copyTo(File(app.dir, "$name.ovd"), overwrite = true).path

    private fun filesIn(update: String): List<String> =
        app.output(System.getProperty("overdub.cli"), "inspect", update)
            .lines()
            .filter { "composeResources/" in it }
            .map { it.substringAfter("generated.resources/").substringBefore(",") }
            .sorted()

    /** What the app prints after each of these updates, `-` is the shipped app. */
    private fun start(vararg updates: String, screen: String = "1 en"): String {
        val (density, language) = screen.split(' ')
        val java = File(System.getProperty("java.home"), "bin/java").path
        val options = listOf("-Djava.awt.headless=true", "-Duser.language=$language", "-cp")
        val libraries = File(installed, "classpath.txt").readText()
        val classpath = File(installed, "app.jar").path + File.pathSeparator + libraries
        return start(listOf(java) + options + classpath + "MainKt", density, *updates)
    }

    private fun start(program: List<String>, density: String, vararg updates: String): String =
        ProcessBuilder(program + density + updates)
            .directory(installed)
            .redirectErrorStream(true)
            .start()
            .inputStream
            .bufferedReader()
            .readText()
            .trim()

    private fun photo(name: String, color: Color, qualifier: String = "") {
        val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        for (i in 0 until 64) image.setRGB(i % 8, i / 8, color.rgb)
        val file = File(app.dir, "$resources/drawable$qualifier/$name.png")
        file.parentFile.mkdirs()
        ImageIO.write(image, "png", file)
    }

    private fun font(name: String, content: String) {
        val bytes = checkNotNull(javaClass.classLoader.getResource(content)).readBytes()
        File(app.dir, "$resources/font/$name.ttf").apply { parentFile.mkdirs() }.writeBytes(bytes)
    }

    private fun shape(color: String) =
        """
        <vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="8dp"
            android:height="8dp" android:viewportWidth="8" android:viewportHeight="8">
            <path android:fillColor="$color" android:pathData="M0,0h8v8h-8z"/>
        </vector>
        """
            .trimIndent()

    private fun sign(color: String) =
        """<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><path fill="$color" d="M0,0h8v8h-8z"/></svg>"""

    private fun added(painter: String, font: String = "null") =
        """
        import androidx.compose.runtime.Composable
        import androidx.compose.ui.graphics.painter.Painter
        import androidx.compose.ui.text.font.Font
        import app.generated.resources.*
        import org.jetbrains.compose.resources.Font
        import org.jetbrains.compose.resources.painterResource

        /** Null as long as there is no such image. */
        @Composable fun addedPainter(): Painter? = $painter

        @Composable fun addedFont(): Font? = $font
        """

    private companion object {
        const val SHIPPED =
            "photo red red, shape green green, sign blue, dense red, tongue red, font full, " +
                "file one, bytes red 720"
        const val CHANGED =
            "photo cyan cyan, shape yellow yellow, sign magenta, dense red, tongue red, " +
                "font right, file two, bytes cyan 748, added magenta full"
        const val RESOURCES = "src/commonMain/composeResources"
        const val UPDATE = "build/overdub/patch/desktop/update.ovd"
        const val ADDRESS = "\nfun address(name: String) = Res.getUri(\"files/deep/\$name.json\")\n"

        const val LIBRARIES =
            """implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
                    implementation("org.jetbrains.compose.components:components-resources:1.13.0")"""

        /** Without versions: the module that starts the app has loaded the plugins. */
        const val UI_BUILD =
            """
            plugins {
                kotlin("multiplatform")
                kotlin("plugin.compose")
                id("org.jetbrains.compose")
                id("at.quickme.overdub")
            }
            compose.resources {
                publicResClass = true
                packageOfResClass = "app.generated.resources"
            }
            kotlin {
                TARGET
                sourceSets.commonMain.dependencies {
                    api("org.jetbrains.compose.foundation:foundation:1.13.0")
                    api("org.jetbrains.compose.components:components-resources:1.13.0")
                }
            }
            """

        const val BUILD =
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                kotlin("plugin.compose") version "2.5.0"
                id("org.jetbrains.compose") version "1.13.0"
                id("at.quickme.overdub") version "VERSION"
            }
            overdub { release = "1.0" }
            kotlin {
                // what Overdub adds must not cause a warning
                compilerOptions { allWarningsAsErrors = true }
                jvm("desktop")
                sourceSets.commonMain.dependencies {
                    $LIBRARIES
                }
                sourceSets.named("desktopMain") { dependencies { implementation(compose.desktop.currentOs) } }
            }
            // a copy, because later builds change the resources in the build folder
            tasks.register<Copy>("installApp") {
                val file = layout.buildDirectory.file("installed/classpath.txt")
                val libraries = files(configurations.named("desktopRuntimeClasspath"))
                inputs.files(libraries)
                from(tasks.named("desktopJar"))
                into(layout.buildDirectory.dir("installed"))
                rename { "app.jar" }
                doLast { file.get().asFile.writeText(libraries.asPath) }
            }
            """

        const val ANDROID_BUILD =
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                kotlin("plugin.compose") version "2.5.0"
                id("com.android.kotlin.multiplatform.library") version "9.5.3"
                id("org.jetbrains.compose") version "1.13.0"
                id("at.quickme.overdub") version "VERSION"
            }
            overdub { release = "1.0" }
            kotlin {
                android {
                    namespace = "test.app"
                    compileSdk { version = release(37) { minorApiLevel = 1 } }
                    minSdk = 26
                    androidResources { enable = true }
                }
                sourceSets.commonMain.dependencies {
                    $LIBRARIES
                }
            }
            """

        /** Never changes: everything in here stays native. */
        const val APP =
            """
            import androidx.compose.foundation.Image
            import androidx.compose.foundation.layout.*
            import androidx.compose.foundation.text.BasicText
            import androidx.compose.runtime.Composable
            import androidx.compose.ui.Modifier
            import androidx.compose.ui.graphics.painter.*
            import androidx.compose.ui.graphics.vector.rememberVectorPainter
            import androidx.compose.ui.text.TextStyle
            import androidx.compose.ui.text.font.Font
            import androidx.compose.ui.text.font.FontFamily
            import androidx.compose.ui.unit.*
            import app.generated.resources.*
            import org.jetbrains.compose.resources.*

            @Composable fun Picture(painter: Painter) = Image(painter, null, Modifier.size(8.dp))

            @Composable fun Icon(resource: DrawableResource) = Picture(painterResource(resource))

            @Composable fun Letter(font: Font) =
                BasicText("A", Modifier.size(8.dp), TextStyle(fontFamily = FontFamily(font), fontSize = 8.sp))

            @Composable fun Screen() = Row {
                Icon(Res.drawable.photo)
                Picture(BitmapPainter(imageResource(Res.drawable.photo)))
                Icon(Res.drawable.shape)
                Picture(rememberVectorPainter(vectorResource(Res.drawable.shape)))
                Icon(Res.drawable.sign)
                Icon(Res.drawable.dense)
                Icon(Res.drawable.tongue)
                Letter(Font(Res.font.block))
                addedPainter()?.let { Picture(it) }
                addedFont()?.let { Letter(it) }
            }

            suspend fun data() =
                try { Res.readBytes("files/deep/rates.json").decodeToString() }
                catch (_: MissingResourceException) { "missing" }

            suspend fun photoBytes() =
                getDrawableResourceBytes(getSystemResourceEnvironment(), Res.drawable.photo)

            suspend fun fontBytes() =
                getFontResourceBytes(getSystemResourceEnvironment(), Res.font.block)

            fun film() = Res.getUri("files/clip.mp4")
            """

        const val MAC_BUILD =
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                kotlin("plugin.compose") version "2.5.0"
                id("org.jetbrains.compose") version "1.13.0"
                id("at.quickme.overdub") version "VERSION"
            }
            overdub { release = "1.0" }
            kotlin {
                macosArm64 { binaries.executable { entryPoint = "main" } }
                sourceSets.commonMain.dependencies {
                    $LIBRARIES
                }
            }
            """

        /** Draws the screen without a window. */
        const val SHOW =
            """
            import androidx.compose.ui.ImageComposeScene
            import androidx.compose.ui.unit.Density
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import kotlinx.coroutines.runBlocking
            import org.jetbrains.skia.Bitmap
            import org.jetbrains.skia.Image

            val names = mapOf(
                0xFFFF0000 to "red", 0xFF00FF00 to "green", 0xFF0000FF to "blue", 0xFFFFFF00 to "yellow",
                0xFF00FFFF to "cyan", 0xFFFF00FF to "magenta", 0xFF000000 to "black", 0L to "nothing",
            )

            fun Bitmap.color(x: Int, y: Int) =
                (getColor(x, y).toLong() and 0xFFFFFFFF).let { names[it] ?: it.toString(16) }

            fun show(density: Int): String {
                val scene = ImageComposeScene(80 * density, 8 * density, Density(density.toFloat())) { Screen() }
                val bitmap = Bitmap.makeFromImage(scene.render())
                scene.close()
                fun at(i: Int, x: Int = 4) = bitmap.color((i * 8 + x) * density, 4 * density)
                fun letter(i: Int) = (at(i, 2) + " " + at(i, 6)).let {
                    mapOf("black black" to "full", "nothing black" to "right")[it] ?: it
                }
                val bytes = runBlocking { Bitmap.makeFromImage(Image.makeFromEncoded(photoBytes())) }
                val file = runBlocking { data() }
                check(film().endsWith("clip.mp4"))
                return "photo " + at(0) + " " + at(1) + ", shape " + at(2) + " " + at(3) +
                    ", sign " + at(4) + ", dense " + at(5) + ", tongue " + at(6) + ", font " + letter(7) +
                    ", file " + file + ", bytes " + bytes.color(4, 4) + " " + runBlocking { fontBytes().size } +
                    (if (at(8) == "nothing") "" else ", added " + at(8) + " " + letter(9))
            }

            /** What the app shows after each of these updates, `-` is the shipped app. */
            @OptIn(at.quickme.overdub.OverdubInternalApi::class)
            fun showAll(density: String, updates: List<String>, read: (String) -> ByteArray) {
                for (update in updates) {
                    if (update == "-") Overdub.uninstall(force = true)
                    else Overdub.install(Overdub.parse(read(update), OverdubApp), live = true, force = true)
                    println(show(density.toInt()))
                }
            }
            """

        const val MAIN =
            """
            import java.io.File

            fun main(arguments: Array<String>) =
                showAll(arguments[0], arguments.drop(1)) { File(it).readBytes() }
            """

        const val MAC_MAIN =
            """
            import kotlinx.cinterop.*
            import platform.posix.*

            @OptIn(ExperimentalForeignApi::class)
            fun main(arguments: Array<String>) =
                showAll(arguments[0], arguments.drop(1)) { path ->
                    val file = checkNotNull(fopen(path, "rb"))
                    fseek(file, 0, SEEK_END)
                    val bytes = ByteArray(ftell(file).toInt())
                    rewind(file)
                    bytes.usePinned { fread(it.addressOf(0), 1u, bytes.size.toULong(), file) }
                    fclose(file)
                    bytes
                }
            """
    }
}
