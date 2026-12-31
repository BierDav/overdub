package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.SmallResources.accessor
import at.quickme.overdub.compiler.SmallResources.file
import at.quickme.overdub.compiler.SmallResources.text
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** Images, fonts, texts and files of an app with several modules. */
class ModuleFilesTest {
    /** The module `ui` has [files], `app` can have some of its own. */
    private fun app(
        ui: String,
        app: String,
        files: List<String>,
        ownFiles: List<String> = emptyList(),
        between: String = "",
        uses: String = "ui",
        uiHead: String = "MODULE: ui(lib)",
    ): String {
        // both are in the same package, so the classes need other names
        val own =
            (listOf("// FILE: Res.kt\n${SmallResources.RES}") + ownFiles).joinToString("\n") {
                it.replace(Regex("\\bRes\\b(?!\\.kt)"), "AppRes").replace("sample/\"", "app/\"")
            }
        return listOf(
                "// PLAIN: lib",
                SmallResources.filesOf(),
                "// $uiHead",
                IMPORTS,
                ui.trimIndent(),
                "// FILE: Res.kt",
                SmallResources.RES,
                files.joinToString("\n"),
                between.trimIndent(),
                "// MODULE: app($uses, lib)",
                IMPORTS,
                app.trimIndent(),
                own,
            )
            .joinToString("\n")
    }

    @Test
    fun `files of a module arrive there and in the module that uses them`() {
        fun version(word: String) =
            app(
                NODES + "\n@Composable fun Logo() { $LOGO }",
                """
                @Composable fun App() {
                    Logo()
                    $LOGO
                    val font = Font(Res.font.block, androidx.compose.ui.text.font.FontWeight.Bold)
                    Text((font as androidx.compose.ui.text.font.TextFont).text)
                    Text(stringResource(Res.string.title))
                    Text(remember { runBlocking { Res.readBytes("files/data.txt") }.decodeToString() })
                    Text((painterResource(AppRes.drawable.own) as Picture).text)
                }
                $SHOW
                """,
                listOf(
                    accessor("drawable", "logo", "$word logo"),
                    accessor("font", "block", "$word font"),
                    text("title", "$word title"),
                    file("files/data.txt", "$word data"),
                ),
                listOf(accessor("drawable", "own", "$word own")),
            )
        val old = Modules(version("old"))
        old.compileHost()
        assertContains(old.run(old.host), shown("old", "asset"))
        val report = old.compileUpdate(version("new"))
        assertFalse("App(" in report, "what only shows a changed image stays native")
        assertContains(old.run(old.host, old.update), shown("new", "file"))
        // only the image of the other module
        val one = version("old").replace("old logo", "new logo")
        old.compileUpdate(one)
        assertContains(old.run(old.host, old.update), "new logo[], new logo[], asset old font")
    }

    private fun shown(word: String, font: String) =
        "root[$word logo[], $word logo[], $font $word font[], $word title[], $word data[], $word own[]]"

    @Test
    fun `code that would show the old file of another module refuses the update`() {
        fun version(word: String, app: String, data: String = "one", more: String = "") =
            app(
                more,
                "$app\nfun result() = \"\"",
                listOf(accessor("drawable", "logo", word), accessor("drawable", "other", "other")) +
                    file("files/data.txt", data),
            )
        val app = Modules(version("one", ""))
        app.compileHost()
        fun refused(code: String, word: String = "two", data: String = "one") =
            app.compileUpdate(version(word, code, data), expectSuccess = false)
        val gift = refused("fun use() = preload(Res.drawable.logo)")
        assertContains(
            gift,
            "file drawable/logo.png of the module 'ui' changed or is new, but App.kt:",
        )
        assertContains(gift, "gives it to org.jetbrains.compose.resources.preload")
        app.compileUpdate(version("two", "fun use() = preload(Res.drawable.other)"))
        refused("fun use(any: DrawableResource) = preload(any)")
        refused("val logo = Res.drawable.logo\nfun use() = preload(logo)")
        assertContains(
            refused("class Home : Tab { override val icon get() = Res.drawable.logo }"),
            "gives it to org.jetbrains.compose.resources.Tab.icon",
        )
        assertContains(
            refused("suspend fun use(reader: ResourceReader) = reader.read(\"any\")"),
            "file drawable/logo.png of the module 'ui' changed or is new, but App.kt:",
        )
        for (address in
            listOf(
                "fun use() = Res.getUri(\"files/data.txt\")",
                "val use = Res::getUri",
            )) assertContains(
            refused(address, "one", "two"),
            "file files/data.txt of the module 'ui' changed or is new, but App.kt:",
        )
        app.compileUpdate(version("one", "fun use() = Res.getUri(\"files/film.mp4\")", "two"))
    }

    @Test
    fun `another module with the plugin is no library`() {
        fun version(word: String, show: String = "", own: String = "") =
            app(
                """
                @Composable fun Show(icon: DrawableResource) = painterResource(icon)
                open class Base { open val icon: DrawableResource get() = Res.drawable.logo }
                $show
                """,
                """
                @Composable fun Use() { Show(AppRes.drawable.own); Show(Res.drawable.logo) }
                $own
                fun result() = ""
                """,
                listOf(accessor("drawable", "logo", word)),
                listOf(accessor("drawable", "own", word)),
            )
        val app = Modules(version("one"))
        app.compileHost()
        app.compileUpdate(version("two"))
        // but it can give the image to one
        val gift =
            app.compileUpdate(
                version("two", show = "fun give(icon: DrawableResource) = preload(icon)"),
                expectSuccess = false,
            )
        assertContains(
            gift,
            "file drawable/own.png of the module that starts the app changed or is new, but Ui.kt:",
        )
        assertContains(gift, " in the module 'ui' gives it to")
        // also if only the other module knows that it is an image
        assertContains(
            app.compileUpdate(
                version(
                    "two",
                    show = "fun picture(model: Any?) = load(model)",
                    own = "fun use() = picture(Res.drawable.logo)",
                ),
                expectSuccess = false,
            ),
            "gives it to org.jetbrains.compose.resources.load",
        )
        // and a library can ask a class of this module for one that it has from there
        assertContains(
            app.compileUpdate(
                version("two", own = "class Home : Base(), Tab"),
                expectSuccess = false,
            ),
            "gives it to org.jetbrains.compose.resources.Tab.icon",
        )
    }

    @Test
    fun `a module that does not ask updates for files refuses them`() {
        fun version(word: String) =
            app(
                "",
                """
                ${Modules.NO_WRAPPERS}
                @Composable fun Use() = painterResource(Res.drawable.logo)
                fun result() = ""
                """,
                listOf(accessor("drawable", "logo", word)),
            )
        val app = Modules(version("one"))
        app.compileHost()
        assertContains(
            app.compileUpdate(version("two"), expectSuccess = false),
            "gives it to org.jetbrains.compose.resources.painterResource",
        )
    }

    /** It offers `painterResource` to the modules above it, but not the way into an update. */
    @Test
    fun `a module that only has texts is below one that shows an image`() {
        fun version(word: String, uses: String) =
            app(
                NODES +
                    """
                    @Composable fun Same() { $LOGO }
                    @Composable fun Changed() { $LOGO; Text("$word") }
                    """
                        .replaceIndent("\n"),
                """
                @Composable fun App() { Same(); Changed(); $LOGO; Text("$word" + texts()) }
                $SHOW
                """,
                listOf(accessor("drawable", "logo", word)),
                uses = "texts, ui",
                uiHead =
                    "MODULE: texts(lib)\n$IMPORTS\n${Modules.NO_WRAPPERS}\n" +
                        "fun texts() = 1\n@Composable fun textOf(text: StringResource) = stringResource(text)\n" +
                        "// MODULE: ui($uses)",
            )
        // and two modules that do not know each other
        for (uses in listOf("texts, lib", "lib")) {
            assertUpdateMatchesNative(version("red", uses), version("blue", uses))
        }
    }

    @Test
    fun `a file behind a module without the plugin refuses the update`() {
        fun version(word: String, plugin: String) =
            app(
                "fun data() = runBlocking { Res.readBytes(\"files/data.txt\") }.decodeToString()",
                "fun result() = design()",
                listOf(file("files/data.txt", word)),
                between = "// $plugin: design(ui, lib)\nfun design() = data()",
                uses = "design",
            )
        val app = Modules(version("one", "PLAIN"))
        app.compileHost()
        assertContains(
            app.compileUpdate(version("two", "PLAIN"), expectSuccess = false),
            "the module 'ui' changed (resource composeResources/sample/files/data.txt), but the app only uses it through a module without the plugin",
        )
        // the report of the update names the file, also if nothing else is different
        val report = assertUpdateMatchesNative(version("one", "MODULE"), version("two", "MODULE"))
        assertContains(report, Regex("module ui: .*\n.*file files/data.txt, 3 bytes"))
    }

    /** The module with the class above it has already looked at what it gives to the library. */
    @Test
    fun `a class inherits an image from another module and gives it to a library`() {
        fun version(logo: String, other: String) =
            app(
                """
                open class Base : Tab { override val icon: DrawableResource get() = Res.drawable.logo }
                """,
                """
                class Home : Base()
                fun result() = runBlocking { getDrawableResourceBytes(ResourceEnvironment(), Res.drawable.other) }.decodeToString() + Home()::class.simpleName
                """,
                listOf(accessor("drawable", "logo", logo), accessor("drawable", "other", other)),
            )
        assertUpdateMatchesNative(version("logo", "one"), version("logo", "two"))
        assertContains(
            refusal(version("one", "other"), version("two", "other")),
            "gives it to org.jetbrains.compose.resources.Tab.icon",
        )
    }

    @Test
    fun `two modules with the same place for their files`() {
        fun version(word: String) =
            app(
                    "",
                    "fun result() = \"\"",
                    listOf(accessor("drawable", "logo", "logo")),
                    listOf(accessor("drawable", "own", word)),
                )
                .replace("composeResources/app/", "composeResources/sample/")
        val app = Modules(version("one"))
        app.compileHost()
        assertContains(
            app.compileUpdate(version("two"), expectSuccess = false),
            "both have their files in composeResources/sample/",
        )
    }

    @Test
    fun `a module without the plugin can show the image`() {
        fun version(word: String) =
            app(
                "",
                "fun result() = old()",
                listOf(accessor("drawable", "logo", word)),
                between =
                    """
                    // PLAIN: design(ui, lib)
                    $IMPORTS
                    @Composable fun Old() = painterResource(Res.drawable.logo)
                    fun old() = ""
                    """
                        .trimIndent(),
                uses = "ui, design",
            )
        assertContains(
            refusal(version("one"), version("two")),
            "file drawable/logo.png of the module 'ui' changed or is new, but its Res is public, " +
                "and 'design' can use it without the plugin",
        )
    }

    private companion object {
        const val IMPORTS = "import org.jetbrains.compose.resources.*"
        const val LOGO = "Text((painterResource(Res.drawable.logo) as Picture).text)"

        /** The nodes of [composeApp] for all modules, and the function that shows them. */
        val NODES = composeApp("").substringBefore("fun result()").trimIndent()
        val SHOW = "fun result()" + composeApp("").substringAfter("fun result()")
    }
}
