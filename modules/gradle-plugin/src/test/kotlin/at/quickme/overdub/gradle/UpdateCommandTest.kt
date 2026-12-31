package at.quickme.overdub.gradle

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `overdub update` in a project with two versions in the store. */
class UpdateCommandTest {
    private val app = TestApp()
    private val dir = app.dir
    private val cli: String = System.getProperty("overdub.cli")
    private val updates = File(dir, "build/overdub/updates")
    private val summary = File(dir, "summary.md")

    init {
        // no daemon may stay for hours after the test
        app.write(
            "gradle.properties",
            "org.gradle.jvmargs=-Xmx1g\norg.gradle.workers.max=2\n" +
                "org.gradle.daemon.idletimeout=60000\norg.gradle.configuration-cache=true\n",
        )
        val gradle = File("../../gradlew").canonicalPath
        app.write("gradlew", "#!/bin/sh\nexec \"$gradle\" -p \"\$PWD\" \"\$@\"\n")
        File(dir, "gradlew").setExecutable(true)
        app.write("src/desktopMain/kotlin/Main.kt", MAIN)
    }

    @Test
    fun `a generated host fetches before composition and confirms an updated screen`() {
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") {
            requests += it.requestURI.path
            val bytes = File(dir, "site" + it.requestURI.path).readBytes()
            it.sendResponseHeaders(200, bytes.size.toLong())
            it.responseBody.use { out -> out.write(bytes) }
        }
        server.start()
        build(coroutines = "1.10.2")
        // as in the README: both keys and the address are only in the build file
        val public = listOf("overdub.key", "overdub.backup.key").map { app.keygen(cli, it) }
        val keys = public.joinToString(prefix = "publicKeys = listOf(", postfix = ")") { "\"$it\"" }
        val address = "http://127.0.0.1:${server.address.port}"
        app.append("build.gradle.kts", "\noverdub {\n$keys\nserver = \"$address\"\n}\n")
        app.write("src/desktopMain/kotlin/Main.kt", LAUNCH)
        fun screen(text: String) =
            app.write(
                "src/commonMain/kotlin/App.kt",
                """
            import androidx.compose.runtime.Composable
            import at.quickme.overdub.app.OverdubApp
            @Composable fun Screen() {
                OverdubApp.UpdateEffect()
                println("$text")
            }
        """,
            )
        screen("shipped")
        app.run("overdubRelease", "classpath")
        install("1.0")
        screen("changed")
        val built = update()
        assertEquals(0, built.exit, built.output)
        val published = app.output(cli, "publish", "--key", "overdub.key", "--to", "site")
        assertContains(published, "is now")
        assertFalse("not known" in published, published)
        try {
            fun launch(mode: String): String =
                app.output(
                    File(System.getProperty("java.home"), "bin/java").path,
                    "-Djava.awt.headless=true",
                    "-cp",
                    File(dir, "installed/1.0").path +
                        File.pathSeparator +
                        File(dir, "build/classpath.txt").readText(),
                    "MainKt",
                    mode,
                )
            assertEquals("downloaded", launch("fetch"))
            assertEquals(1, requests.size)
            assertEquals("changed", launch("short"))
            val memory = File(dir, "files/overdub/memory")
            assertContains(memory.readText(), "new 1")
            assertEquals("changed", launch("healthy"))
            assertContains(memory.readText(), "worked 0")
        } finally {
            server.stop(0)
        }
        app.delete()
    }

    @Test
    fun `one command builds the updates for all versions in the store`() {
        build(coroutines = "1.10.2")
        source(text = "first", price = "\"EUR\"")
        app.run("overdubRelease", "classpath")
        install("1.0")
        source(text = "second", price = CURRENCY)
        app.run("overdubRelease", "-Poverdub.release=1.1")
        install("1.1")

        // only the second version has an entry for the class Currency
        val unchanged = update("--check")
        assertEquals(0, unchanged.exit, unchanged.output)
        assertContains(unchanged.output, "1.0      desktop  needs a store release")
        assertContains(unchanged.output, "Price.kt:1: ")
        assertContains(unchanged.output, "1.1      desktop  nothing changed")
        assertContains(
            summary.readText(),
            "| <code>desktop</code> | needs a store release<br><code>",
        )
        assertFalse(File(updates, "1.1").exists(), "there is nothing to publish")

        source(text = "now", price = "\"EUR\"")
        val both = update()
        assertEquals(0, both.exit, both.output)
        assertContains(both.output, "This can go out as an update.")
        val first = File(updates, "1.0/desktop.ovd")
        val second = File(updates, "1.1/desktop.ovd")
        assertEquals("first EUR", start("1.0"))
        assertEquals("now EUR", start("1.0", first))
        assertEquals("second EUR", start("1.1"))
        assertEquals("now EUR", start("1.1", second))
        assertNotEquals(first.readBytes().toList(), second.readBytes().toList())
        app.keygen(cli)
        app.output(cli, "publish", first.path, second.path, "--key", "overdub.key", "--to", "site")
        assertEquals(2, File(dir, "site").list()?.size)

        source(text = "now", price = "$CURRENCY + \"!\"")
        val one = update()
        assertEquals(1, one.exit, one.output)
        assertContains(one.output, "1.0      desktop  needs a store release")
        assertContains(one.output, "1.1      desktop  update, ")
        assertFalse(first.exists(), "the update of the last run does not have this change")
        assertEquals("now EUR!", start("1.1", second))
        app.delete()
    }

    /** Versions with the same code, or of the same family, get one update. */
    @Test
    fun `each version keeps its own keys`() {
        build(coroutines = "1.10.2")
        val keys = "providers.gradleProperty(\"keys\").map { it.split(',') }.orElse(emptyList())"
        app.append("build.gradle.kts", "\noverdub { publicKeys = $keys }\n")
        val count = "at.quickme.overdub.app.OverdubApp.publicKeys.size.toString()"
        val both = "${BuildFileTest.KEY},${BuildFileTest.OTHER_KEY}"
        fun release(name: String, keys: String) {
            app.run("overdubRelease", "classpath", "-Poverdub.release=$name", "-Pkeys=$keys")
            install(name)
        }
        source(text = "first", price = count)
        release("1.0", BuildFileTest.KEY)
        release("1.1", both)
        source(text = "second", price = count)
        release("1.2", both)
        assertContains(update("--check").output, "1.2      desktop  nothing changed")

        source(text = "now", price = "$count + \"!\"")
        val result = update()
        assertEquals(0, result.exit, result.output)
        assertContains(result.output, "1.1      desktop  same app as desktop 1.0, same update")
        val first = File(updates, "1.0/desktop.ovd")
        assertEquals("now 1!", start("1.0", first))
        assertEquals("now 2!", start("1.1", first))
        assertEquals("now 2!", start("1.2", File(updates, "1.2/desktop.ovd")))
        app.delete()
    }

    /** As if a mistake in the compiler plugin had been fixed since the app went to the store. */
    @Test
    fun `an app that another version of Overdub has built gets updates`() {
        val other = app.addOtherVersion()
        app.append("settings.gradle.kts", "include(\":core\")\n")
        app.write("core/build.gradle.kts", CORE)
        fun core(price: String) {
            app.write("core/src/desktopMain/kotlin/Core.kt", "fun currency(): String = $price")
            app.write(
                "core/src/commonMain/composeResources/values/strings.xml",
                "<resources><string name=\"title\"> Shop</string></resources>",
            )
        }
        app.write("core/src/desktopMain/kotlin/Title.kt", TITLE)
        build(coroutines = "1.10.2", "implementation(project(\":core\"))")
        source(text = "first", price = "currency() + title()")
        core("\"EUR\"")
        app.run("overdubRelease", "classpath", "-Poverdub.built=$other")
        install("1.0")
        val manifest = File(dir, "overdub/1.0/desktop.manifest").readLines()
        assertContains(manifest.first { it.startsWith("V\t") }, "\toverdub $other")
        val classes = File(dir, "build/classes/kotlin/desktop/main/AppKt.class")
        val built = classes.readBytes().toList()

        val same = update()
        assertContains(same.output, "1.0      desktop  nothing changed")
        core("\"USD\"")
        val changed = update()
        assertEquals(0, changed.exit, changed.output)
        assertContains(changed.output, "built with another version of Overdub")
        // only the one function, although every hash of the two plugins is different
        assertContains(changed.output, Regex("1\\.0      desktop  update, \\d+ KB, 1 function\\n"))
        assertEquals("first EUR Shop", start("1.0"))
        assertEquals("first USD Shop", start("1.0", File(updates, "1.0/desktop.ovd")))
        assertEquals(built, classes.readBytes().toList(), "the app of the last build stays")

        core(CURRENCY)
        assertContains(update().output, "1.0      desktop  needs a store release")
        val gradle = app.runner("overdubUpdate", "-Poverdub.mode=patch").buildAndFail().output
        assertContains(gradle, "Run `overdub update`")
        app.delete()
    }

    @Test
    fun `versions that differ only in a module or a library do not share an update`() {
        app.append("settings.gradle.kts", "include(\":core\")\n")
        val module = "plugins { kotlin(\"multiplatform\") }\nkotlin { jvm(\"desktop\") }\n"
        app.write("core/build.gradle.kts", module)
        fun core(name: String) =
            app.write("core/src/commonMain/kotlin/Core.kt", "fun currency() = \"$name\"")
        val library = "implementation(project(\":core\"))"
        source(text = "first", price = "currency()")
        fun release(name: String) {
            app.run("overdubRelease", "-Poverdub.release=$name")
        }
        build(coroutines = "1.10.2", library)
        core("EUR")
        release("1.0")
        core("USD")
        release("1.1")
        build(coroutines = "1.11.0", library)
        release("1.2")
        release("1.3")
        fun build(release: String) = File(dir, "overdub/$release/desktop.manifest").readLines()[0]
        val builds = listOf("1.0", "1.1", "1.2").map(::build)
        assertEquals(builds, builds.distinct(), "the server and the apps go only by this ID")
        assertEquals(build("1.2"), build("1.3"), "nothing is different")

        source(text = "now", price = "currency()")
        val result = update()
        assertContains(result.output, "1.0      desktop  needs a store release")
        assertContains(result.output, "project ':core' has other code")
        assertContains(result.output, "1.1      desktop  needs a store release")
        assertContains(result.output, "1.2      desktop  update, ")
        assertContains(result.output, "1.3      desktop  same app as desktop 1.2, same update")
        app.delete()
    }

    /** Its images and files cannot be in an update yet, its texts can. */
    @Test
    fun `a change in another module with the plugin is a part of the update`() {
        app.append("settings.gradle.kts", "include(\":core\")\n")
        app.write("core/build.gradle.kts", CORE)
        fun core(price: String, title: String, content: String = "1") {
            app.write("core/src/desktopMain/kotlin/Core.kt", "fun currency(): String = $price")
            app.write("core/src/desktopMain/resources/prices.txt", content)
            val resources = "core/src/commonMain/composeResources"
            app.write("$resources/files/prices.json", content)
            app.write(
                "$resources/drawable/dot.xml",
                "<vector android:width=\"${content}dp\" xmlns:android=\"http://schemas.android.com/apk/res/android\"/>",
            )
            app.write(
                "$resources/values/strings.xml",
                "<resources><string name=\"title\">$title</string></resources>",
            )
        }
        app.write("core/src/desktopMain/kotlin/Title.kt", TITLE)
        build(coroutines = "1.10.2", "implementation(project(\":core\"))")
        source(text = "first", price = "currency() + title()")
        core("\"EUR\"", title = " Shop")
        app.run("overdubRelease", "classpath")
        install("1.0")

        source(text = "now", price = "currency() + title() + \"!\"")
        core("\"USD\"", title = " Store")
        val both = update()
        assertEquals(0, both.exit, both.output)
        assertContains(both.output, "1.0      desktop  update, ")
        assertEquals("first EUR Shop", start("1.0"))
        assertEquals("now USD Store!", start("1.0", File(updates, "1.0/desktop.ovd")))

        core(CURRENCY, title = " Store")
        val refused = update("--check")
        assertEquals(0, refused.exit, refused.output)
        assertContains(refused.output, "1.0      desktop  needs a store release")
        assertContains(refused.output, Regex("    :core \\S*Core.kt:1: "))

        core("\"USD\"", title = " Store", content = "2")
        val files = update()
        assertEquals(1, files.exit, files.output)
        val changed = ":core files changed since the store build: file '"
        assertContains(
            files.output,
            "${changed}src/desktopMain/resources/prices.txt' has other content",
        )
        assertContains(
            files.output,
            ":core file files/prices.json changed or is new",
            message = "without Compose UI nothing leads the module to the files of an update",
        )
        assertContains(files.output, ":core resource file drawable/dot.xml changed or is new")
        assertContains(files.output, "or its module does not use org.jetbrains.compose.ui:ui")
        app.delete()
    }

    /** The data of `:core` is different in the two: each release has its own file of it. */
    @Test
    fun `two apps that share a module`() {
        app.append("settings.gradle.kts", "include(\":core\", \":one\", \":two\")\n")
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.5.0" apply false
                kotlin("plugin.compose") version "2.5.0" apply false
                id("at.quickme.overdub") version "${app.version}" apply false
            }
            """,
        )
        fun core(name: String) =
            app.write("core/src/commonMain/kotlin/Core.kt", "fun currency(): String = \"$name\"")
        val plugins = "kotlin(\"multiplatform\"); id(\"at.quickme.overdub\")"
        app.write("core/build.gradle.kts", "plugins { $plugins }\nkotlin { jvm(\"desktop\") }")
        for (name in listOf("one", "two")) {
            app.write(
                "$name/build.gradle.kts",
                """
                plugins { $plugins; kotlin("plugin.compose") }
                overdub { release = "1.0" }
                kotlin {
                    jvm("desktop")
                    sourceSets.commonMain.dependencies {
                        implementation(project(":core"))
                        implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                    }
                }
                """,
            )
            app.write("$name/src/commonMain/kotlin/App.kt", "fun text() = \"$name \" + currency()")
        }
        for ((name, currency) in listOf("one" to "EUR", "two" to "USD")) {
            core(currency)
            app.run(":$name:overdubRelease")
        }
        core("CHF")
        val result = update()
        assertEquals(0, result.exit, result.output)
        assertContains(result.output, "1.0      one desktop  update, ")
        assertContains(result.output, "1.0      two desktop  update, ")
        app.delete()
    }

    @Test
    fun `what is not Kotlin counts as well`() {
        build(coroutines = "1.11.0")
        fun files(content: String) {
            app.write(
                "src/desktopMain/java/shop/Names.java",
                "package shop;\nclass Names { $content }\n",
            )
            app.write("src/desktopMain/resources/prices.txt", content)
        }
        fun limit(n: Int) = app.write("src/desktopMain/kotlin/Limit.kt", "const val LIMIT = $n")
        files("")
        limit(1)
        source(text = "first", price = "\"EUR\"")
        app.run("overdubRelease")
        assertContains(update().output, "nothing changed")

        // Java copies the value of a constant
        limit(2)
        assertContains(update().output, "Java code in the module that starts the app would keep")
        limit(1)

        val java = File(dir, "src/desktopMain/java/shop/Names.java")
        java.writeText(java.readText().replace("\n", "\r\n"))
        assertContains(update().output, "nothing changed", message = "only other line ends")

        files("int a;")
        val result = update()
        assertContains(result.output, "1.0      desktop  needs a store release")
        val changed = "files changed since the store build: file 'src/desktopMain/"
        assertContains(result.output, "${changed}java/shop/Names.java' has other content")
        assertContains(result.output, "${changed}resources/prices.txt' has other content")
        // the running app keeps its files, and hot reload goes on
        app.run("overdubUpdateDesktop", "-Poverdub.mode=dev")

        app.write("build/overdub/patch/gone/update.ovd", "of another release")
        files("")
        app.run("overdubUpdate", "-Poverdub.mode=patch")
        assertEquals(listOf("desktop"), File(dir, "build/overdub/patch").list()?.toList())
        app.delete()
    }

    @Test
    fun `an image and a file of Compose come with an update`() {
        build(
            coroutines = "1.11.0",
            COMPOSE_LIBRARIES,
            "id(\"org.jetbrains.compose\") version \"1.13.0\"",
        )
        source(text = "", price = "\"EUR\"")
        app.write("src/commonMain/kotlin/App.kt", SHOW)
        fun resources(color: String, rate: String) {
            val files = "src/commonMain/composeResources"
            app.write("$files/drawable/logo.xml", "<vector><path fillColor=\"$color\"/></vector>")
            app.write("$files/files/rates.json", rate)
        }
        resources(color = "red", rate = "1.1")
        app.run("overdubRelease", "classpath", "desktopProcessResources")
        install("1.0")
        val shipped = File(dir, "build/processedResources/desktop/main")
        assertTrue(shipped.copyRecursively(File(dir, "installed/1.0"), overwrite = true))
        assertEquals("red 1.1 EUR", start("1.0"))
        assertContains(update("--check").output, "1.0      desktop  nothing changed")

        // no line of Kotlin has changed
        resources(color = "red", rate = "1.2")
        assertContains(update().output, Regex("1\\.0      desktop  update, \\d+ KB, 1 file\\n"))
        val update = File(updates, "1.0/desktop.ovd")
        assertEquals("red 1.2 EUR", start("1.0", update))
        resources(color = "blue", rate = "1.2")
        assertContains(update().output, "1.0      desktop  update, ")
        assertEquals("blue 1.2 EUR", start("1.0", update))
        assertEquals("red 1.1 EUR", start("1.0"))

        val address = "\"\" + app.generated.resources.Res.getUri(\"files/rates.json\")"
        app.write("src/desktopMain/kotlin/Price.kt", "fun price(): String = $address")
        val refused = update()
        assertEquals(1, refused.exit, refused.output)
        assertContains(refused.output, "1.0      desktop  needs a store release")
        assertContains(refused.output, "file files/rates.json changed or is new, but Price.kt:1 ")
        assertFalse(update.exists())
        app.delete()
    }

    @Test
    fun `code that does not compile is never a store release`() {
        build(coroutines = "1.10.2")
        source(text = "first", price = "\"EUR\"")
        app.run("overdubRelease")

        // Both at once: the libraries alone would only need a store release.
        build(coroutines = "1.11.0")
        source(text = "now", price = "5")
        val broken = update("--check")
        assertEquals(1, broken.exit, broken.output)
        assertContains(broken.output, "e: file://")
        assertContains(broken.output, "Price.kt:1:")
        assertFalse("store release" in broken.output, broken.output)

        source(text = "now", price = "\"EUR\"")
        val libraries = update("--check")
        assertEquals(0, libraries.exit, libraries.output)
        assertContains(libraries.output, "1.0      desktop  needs a store release")
        assertContains(libraries.output, "kotlinx-coroutines-core-jvm: 1.10.2 -> 1.11.0")

        val gradle = app.runner("overdubUpdate", "-Poverdub.mode=patch").buildAndFail().output
        assertContains(gradle, "this change cannot be an update for desktop")
        assertContains(
            app.runner("overdubUpdate").buildAndFail().output,
            "updates need -Poverdub.mode=patch",
        )
        val unknown = arrayOf("-Poverdub.mode=patch", "-Poverdub.release=2.0")
        assertContains(
            app.runner("overdubUpdate", *unknown).buildAndFail().output,
            "An update needs the files that `overdubRelease` has kept",
        )
        app.delete()
    }

    private class Run(val exit: Int, val output: String)

    private fun update(vararg arguments: String): Run {
        val command = ProcessBuilder(cli, "update", *arguments).directory(dir)
        command.environment()["GITHUB_STEP_SUMMARY"] = summary.path
        val process = command.redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        return Run(process.waitFor(), output)
    }

    /** Copies the app: the next store build writes to the same place. */
    private fun install(release: String) {
        val classes = File(dir, "build/classes/kotlin/desktop/main")
        assertTrue(classes.copyRecursively(File(dir, "installed/$release")))
        assertTrue(File(dir, "overdub/$release/desktop.manifest").exists())
    }

    private fun start(release: String, update: File? = null): String {
        val classes = File(dir, "installed/$release").path
        val libraries = File(dir, "build/classpath.txt").readText()
        val java = File(System.getProperty("java.home"), "bin/java").path
        val classpath = classes + File.pathSeparator + libraries
        return app.output(
            java,
            // Compose asks for the screen, and a Mac with a locked one lets it wait for minutes.
            "-Djava.awt.headless=true",
            "-cp",
            classpath,
            "MainKt",
            *listOfNotNull(update?.path).toTypedArray(),
        )
    }

    private fun source(text: String, price: String) {
        app.write("src/commonMain/kotlin/App.kt", "fun text(): String = \"$text\"")
        app.write("src/desktopMain/kotlin/Price.kt", "fun price(): String = $price")
    }

    private fun build(coroutines: String, library: String = "", plugin: String = "") =
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.5.0"
                kotlin("plugin.compose") version "2.5.0"
                $plugin
                id("at.quickme.overdub") version "${app.version}"
            }
            overdub { release = "1.0" }
            kotlin {
                jvm("desktop")
                sourceSets.commonMain.dependencies {
                    implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core") { version { strictly("$coroutines") } }
                    $library
                }
            }
            tasks.register("classpath") {
                val file = layout.buildDirectory.file("classpath.txt")
                val files = files(configurations.named("desktopRuntimeClasspath"))
                inputs.files(files)
                outputs.file(file)
                doLast { file.get().asFile.writeText(files.asPath) }
            }
            """,
        )

    private companion object {
        const val LAUNCH =
            """
            import androidx.compose.runtime.*
            import at.quickme.overdub.app.OverdubApp
            import java.io.File
            import kotlinx.coroutines.*

            private object Tree : AbstractApplier<Unit>(Unit) {
                override fun insertTopDown(index: Int, instance: Unit) {}
                override fun insertBottomUp(index: Int, instance: Unit) {}
                override fun remove(index: Int, count: Int) {}
                override fun move(from: Int, to: Int, count: Int) {}
                override fun onClear() {}
            }

            fun main(args: Array<String>) = runBlocking {
                OverdubApp.start("files") {}
                if (args[0] == "fetch") {
                    withTimeout(10000) { while (!File("files/overdub/next").exists()) delay(10) }
                    OverdubApp.start("files") {}
                    delay(200)
                    println("downloaded")
                } else {
                    val recomposer = Recomposer(coroutineContext)
                    val ui = Composition(Tree, recomposer)
                    ui.setContent { Screen() }
                    delay(if (args[0] == "short") 100L else 5500L)
                    ui.dispose()
                    recomposer.cancel()
                }
            }
        """
        const val COMPOSE_LIBRARIES =
            """
                    implementation("org.jetbrains.compose.components:components-resources:1.13.0")
                    implementation(compose.desktop.currentOs)
            """
        const val SHOW =
            """
            import app.generated.resources.*
            import kotlinx.coroutines.runBlocking
            import org.jetbrains.compose.resources.*

            fun text(): String = runBlocking {
                val logo = getDrawableResourceBytes(getSystemResourceEnvironment(), Res.drawable.logo)
                val color = logo.decodeToString().substringAfter('"').substringBefore('"')
                color + " " + Res.readBytes("files/rates.json").decodeToString()
            }
            """
        const val CURRENCY = "java.util.Currency.getInstance(\"EUR\").currencyCode"
        const val CORE =
            """
            plugins {
                kotlin("multiplatform")
                kotlin("plugin.compose")
                id("org.jetbrains.compose") version "1.13.0"
                id("at.quickme.overdub")
            }
            kotlin {
                jvm("desktop")
                sourceSets.commonMain.dependencies {
                    implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                    implementation("org.jetbrains.compose.components:components-resources:1.13.0")
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                }
            }
            """
        // Compose would ask the screen what it is like, and a server has none.
        const val TITLE =
            """
            import app.core.generated.resources.*
            import kotlinx.coroutines.runBlocking
            import org.jetbrains.compose.resources.*

            @OptIn(InternalResourceApi::class)
            private val screen =
                ResourceEnvironment::class.java.constructors.single().newInstance(
                    LanguageQualifier("en"), ScriptQualifier(""), RegionQualifier("US"),
                    ThemeQualifier.LIGHT, DensityQualifier.MDPI,
                ) as ResourceEnvironment

            fun title(): String = runBlocking { getString(screen, Res.string.title) }
            """
        const val MAIN =
            """
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import java.io.File

            @OptIn(at.quickme.overdub.OverdubInternalApi::class)
            fun main(arguments: Array<String>) {
                arguments.firstOrNull()?.let { Overdub.install(Overdub.parse(File(it).readBytes(), OverdubApp)) }
                println(text() + " " + price())
            }
            """
    }
}
