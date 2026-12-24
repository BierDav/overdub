package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.SmallResources.accessor
import at.quickme.overdub.compiler.SmallResources.app
import at.quickme.overdub.compiler.SmallResources.file
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Images, fonts and files in updates. `ResourcesTest` of the Gradle plugin does it with the real
 * library, here are the cases that need many builds.
 */
class ResourceFilesTest {
    @Test
    fun `native code gets the files of an update, on Android the fonts, too`() {
        fun version(
            icon: String,
            block: String,
            data: String,
            extra: String,
            vararg files: String,
        ) =
            app(
                composeApp(
                    """
                    @Composable fun Icon(resource: DrawableResource) { Text((painterResource(resource) as Picture).text) }
                    @Composable fun Extra() { $extra }
                    @Composable fun App() {
                        Icon(Res.drawable.icon)
                        val font = Font(Res.font.block, androidx.compose.ui.text.font.FontWeight.Bold)
                        Text((font as androidx.compose.ui.text.font.TextFont).text + font.weight.weight)
                        Text(remember { runBlocking { Res.readBytes("files/data.txt") }.decodeToString().trim() })
                        Extra()
                    }
                    """
                ),
                accessor("drawable", "icon", icon),
                accessor("font", "block", block),
                file("files/data.txt", data),
                *files,
            )
        val app = Build(version("old icon", "old font", "old data", ""))
        app.compileHost()
        assertContains(
            app.run(app.host, patched = false),
            "root[old icon[], asset old font700[], old data[]]",
        )
        val report =
            app.compilePatch(
                version(
                    "new icon",
                    "new font",
                    "new data",
                    "Icon(Res.drawable.added)",
                    accessor("drawable", "added", "added"),
                )
            )
        for (path in
            listOf(
                "drawable/icon.png",
                "drawable/added.png",
                "font/block.ttf",
                "files/data.txt",
            )) assertContains(report, "  file $path, ")
        assertContains(report, "  ~ sample/Extra(")
        assertFalse("sample/App(" in report, "what only shows a changed image stays native")
        assertContains(
            app.run(app.host, patched = true),
            "root[new icon[], file new font700[], new data[], added[]]",
        )
    }

    @Test
    fun `a removed file is missing after the update`() {
        fun version(more: String, vararg files: String) =
            app(
                """
                import kotlinx.coroutines.runBlocking
                fun read(path: String) =
                    try { runBlocking { Res.readBytes(path) }.decodeToString().trim() }
                    catch (e: MissingResourceException) { "missing" }
                fun result() = read("files/rates.json") + ", " + read("files/other.json")
                $more
                """,
                *files,
            )
        val rates = file("files/rates.json", "one")
        val other = file("files/other.json", "other")
        val app = Build(version("", rates, other))
        app.compileHost()
        assertEquals("one, other", app.run(app.host, patched = false))
        assertContains(app.compilePatch(version("", other)), "  - file files/rates.json")
        assertEquals("missing, other", app.run(app.host, patched = true))

        val address = "fun address() = Res.getUri(\"files/rates.json\")"
        assertContains(
            app.compilePatch(version(address, other), expectSuccess = false),
            "file files/rates.json was removed, but App.kt:",
        )
    }

    @Test
    fun `an address of a file that the update brings refuses it`() {
        fun version(data: String, more: String = "", page: String = "a") =
            app(
                "$USE_ALL\n$more",
                accessor("drawable", "icon", "icon"),
                file("files/data.txt", data),
                file("files/site/style.css", page),
                file("files/site/index.html", "page"),
                file("files/film.mp4", "film"),
            )
        val app = Build(version("one"))
        app.compileHost()
        fun refused(changed: String): String {
            val messages = app.compilePatch(changed, expectSuccess = false)
            assertFalse(app.patch.exists(), "a refused patch must not leave a file behind")
            return messages
        }
        assertContains(app.compilePatch(version("two")), "  file files/data.txt, ")
        val address = refused(version("two", "fun address() = Res.getUri(\"files/data.txt\")"))
        assertContains(address, "file files/data.txt changed or is new, but App.kt:")
        assertContains(address, "asks for an address with getUri")
        refused(version("two", "fun address(name: String) = Res.getUri(name)"))
        refused(version("two", "fun address(name: String) = Res.getUri(\"files/\" + name)"))
        refused(version("two", "val address: (String) -> String = Res::getUri"))
        app.compilePatch(version("two", "fun address() = Res.getUri(\"files/film.mp4\")"))
        app.compilePatch(version("two", "fun address(n: Int) = Res.getUri(\"files/${'$'}n.mp4\")"))
        // a page finds what is next to it, and nothing else
        val site = "fun address() = Res.getUri(\"files/site/index.html\")"
        app.compilePatch(version("two", site))
        assertContains(refused(version("two", site, page = "b")), "file files/site/style.css")
    }

    @Test
    fun `code that reads an image without asking the update refuses it`() {
        fun version(icon: String, more: String) =
            app(
                "$USE_ALL\n$more",
                accessor("drawable", "icon", icon),
                accessor("drawable", "other", "other"),
            )
        val app = Build(version("one", ""))
        app.compileHost()
        fun refused(more: String) = app.compilePatch(version("two", more), expectSuccess = false)
        app.compilePatch(version("two", "fun use() = preload(Res.drawable.other)"))
        val gift = refused("fun use() = preload(Res.drawable.icon)")
        assertContains(gift, "file drawable/icon.png changed or is new, but App.kt:")
        assertContains(gift, "gives it to org.jetbrains.compose.resources.preload")
        assertContains(refused("fun use(any: DrawableResource) = preload(any)"), "gives it to")
        val own = "suspend fun use(reader: ResourceReader) = reader.read(\"any\")"
        assertContains(refused(own), "uses a ResourceReader itself")
        assertContains(
            refused("@Composable fun use() = LocalResourceReader.current"),
            "uses a ResourceReader itself",
        )
    }

    @Test
    fun `an app with an unknown version of Compose refuses files, and never forgets them`() {
        val library =
            SmallResources.LIBRARY.replace("getResourceItemByEnvironment", "itemByEnvironment")
        fun version(icon: String, data: String) =
            app(
                USE_ALL,
                accessor("drawable", "icon", icon),
                file("files/data.txt", data),
                library = library,
            )
        val app = Build(version("one", "one"))
        app.compileHost()
        app.compilePatch(version("one", "one"))
        val unknown = "it was built with a version of Compose that Overdub does not know"
        val image = app.compilePatch(version("two", "one"), expectSuccess = false)
        assertContains(image, "changed or is new (icon; icon.kt:")
        assertContains(image, unknown)
        val data = app.compilePatch(version("one", "two"), expectSuccess = false)
        assertContains(data, "file files/data.txt changed or is new")
        assertContains(data, unknown)
        val without = app(USE_ALL, accessor("drawable", "icon", "one"), library = library)
        val removed = app.compilePatch(without, expectSuccess = false)
        assertContains(removed, "file files/data.txt was removed")
        assertContains(removed, unknown)
    }

    @Test
    fun `an image without a known accessor refuses the update`() {
        fun version(icon: String) =
            app(
                """
                fun packed(name: String) = lazy { DrawableResource(name, setOf()) }
                val Res.drawable.icon: DrawableResource by packed("icon")
                $USE_ALL
                """,
                file("drawable/icon.png", icon),
            )
        val app = Build(version("one"))
        app.compileHost()
        val messages = app.compilePatch(version("two"), expectSuccess = false)
        assertContains(messages, "file drawable/icon.png changed or is new")
        assertContains(messages, "no accessor as Compose generates it reads the file")
    }

    @Test
    fun `two builds with different files do not take each other's updates`() {
        fun version(data: String) = app(USE_ALL, file("files/data.txt", data))
        fun hostOf(data: String) =
            Build(version(data)).let {
                it.compileHost()
                it.manifestLines().first()
            }
        assertEquals(hostOf("one"), hostOf("one"))
        assertFalse(hostOf("one") == hostOf("two"))
    }

    private companion object {
        const val USE_ALL =
            "@Composable fun Use(r: DrawableResource) = painterResource(r)\nfun result() = \"\""
    }
}
