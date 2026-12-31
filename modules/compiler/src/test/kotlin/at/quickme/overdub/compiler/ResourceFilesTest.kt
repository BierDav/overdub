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
        // and a sound, a subtitle or an image finds nothing
        for (name in listOf("ding.caf", "film.srt", "film.vtt", "logo.svg", "move.lottie")) app
            .compilePatch(version("two", "fun address() = Res.getUri(\"files/$name\")"))
        // a page finds what is next to it
        val site = "fun address() = Res.getUri(\"files/site/index.html\")"
        assertContains(refused(version("one", site, page = "b")), "file files/site/style.css")
        // or in a folder next to its own, or any other
        val deep = "fun address() = Res.getUri(\"files/pages/html/index.html\")"
        assertContains(refused(version("two", deep)), "file files/data.txt")
        assertContains(refused(version("one", deep, page = "b")), "file files/site/style.css")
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
    fun `a class of the app can hold an image`() {
        fun version(icon: String) =
            app(
                """
                data class Entry(val icon: DrawableResource, val more: List<DrawableResource>)
                @JvmInline value class Icon(val icon: DrawableResource)
                val entries = setOf(Entry(Res.drawable.icon, listOf(Res.drawable.icon)))
                val icons = setOf(Icon(Res.drawable.icon))
                $USE_ALL
                """,
                accessor("drawable", "icon", icon),
            )
        val app = Build(version("one"))
        app.compileHost()
        assertContains(app.compilePatch(version("two")), "  file drawable/icon.png, ")
    }

    @Test
    fun `code that Overdub cannot see would still show the old image`() {
        fun version(
            icon: String,
            text: String = "(painterResource(Res.drawable.icon) as Picture).text",
        ) =
            app(
                composeApp("@Composable fun App() { Text($text) }"),
                accessor("drawable", "icon", icon),
            )
        val app = Build(version("old"))
        app.compileHost()
        val report = app.compilePatch(version("new"))
        assertContains(app.run(app.host, patched = true), "root[new[]]")
        assertContains(
            app.compilePatch(version("new", "textOf(Res.drawable.icon)"), expectSuccess = false),
            "gives it to org.jetbrains.compose.resources.textOf, which",
        )

        val note = "note: Res is public, and code outside of this module still shows the old "
        assertContains(report, note + "drawable/icon.png")
        fun ofModule(icon: String) =
            version(icon).replace("val Res.drawable", "internal val Res.drawable")
        val other = Build(ofModule("old"))
        other.compileHost()
        assertFalse(note in other.compilePatch(ofModule("new")))
    }

    @Test
    fun `an image that a library asks for refuses the update`() {
        fun version(icon: String, more: String) =
            app(
                "$USE_ALL\n$more",
                accessor("drawable", "icon", icon),
                accessor("drawable", "other", "other"),
            )
        val app = Build(version("one", ""))
        app.compileHost()
        fun home(icon: String) = "class Home(val dark: Boolean) : Tab { override val icon $icon }"
        fun refused(more: String) = app.compilePatch(version("two", more), expectSuccess = false)
        val asked = refused(home("get() = Res.drawable.icon"))
        assertContains(asked, "file drawable/icon.png changed or is new, but App.kt:")
        assertContains(asked, "gives it to org.jetbrains.compose.resources.Tab.icon")
        refused(home("= Res.drawable.icon"))
        refused(home("get() = if (dark) Res.drawable.other else Res.drawable.icon"))
        refused("class Home(override val icon: DrawableResource) : Tab")
        app.compilePatch(version("two", home("get() = Res.drawable.other")))
        refused(
            """
            class Home : Tab {
                override var icon: DrawableResource = Res.drawable.other
                fun mark() { icon = Res.drawable.icon }
            }
            """
        )
        assertContains(
            refused("val source = Source { Res.drawable.icon }"),
            "resources.Source.icon,",
        )
        app.compilePatch(version("two", "val source = Source { Res.drawable.other }"))
        // it shows nothing itself
        val list = "object : AbstractList<DrawableResource>() { override val size = 1"
        val get = "override fun get(index: Int) = Res.drawable.icon }"
        app.compilePatch(version("two", "fun icons(): List<DrawableResource> = $list; $get"))

        assertContains(refused("fun use() = load(Res.drawable.icon)"), "resources.load, which")
        refused("fun use(icon: DrawableResource) = load(icon)")
        app.compilePatch(version("two", "fun use() = load(Res.drawable.other)"))
        app.compilePatch(
            version("two", "fun use() = java.util.Objects.hashCode(Res.drawable.icon)")
        )
    }

    @Test
    fun `a library without an image does not refuse the update`() {
        fun version(icon: String, more: String) =
            app(
                "import androidx.compose.runtime.Composable\n$USE_ALL\n$more",
                accessor("drawable", "icon", icon),
                accessor("drawable", "other", "other"),
            )
        val app = Build(version("one", ""))
        app.compileHost()
        app.compilePatch(
            version(
                "two",
                """
                class Plain : Entry { override val icon: DrawableResource? = null }
                class Late : Entry { override val icon: DrawableResource? get() = null }
                @Composable fun Screen() { Button("OK"); Button("OK", null) }
                fun use(header: Header, dark: Boolean): Int {
                    header.icon = null
                    header.icon = if (dark) Res.drawable.other else null
                    return button("OK") + button("OK", null) + button("OK", if (dark) error("no") else null)
                }
                """,
            )
        )
        fun refused(more: String) = app.compilePatch(version("two", more), expectSuccess = false)
        assertContains(
            refused("fun use() = button(\"OK\", Res.drawable.icon)"),
            "gives it to org.jetbrains.compose.resources.button, which",
        )
        refused("fun use(dark: Boolean) = button(\"OK\", if (dark) Res.drawable.icon else null)")
        refused("fun use(header: Header) { header.icon = Res.drawable.icon }")
        refused("@Composable fun Screen() { Button(\"OK\", Res.drawable.icon) }")
    }

    @Test
    fun `a class that only inherits an image of a library does not refuse the update`() {
        fun version(icon: String, more: String) =
            app(
                "$USE_ALL\n$more",
                accessor("drawable", "icon", icon),
                accessor("drawable", "other", "other"),
            )
        val app = Build(version("one", ""))
        app.compileHost()
        fun home(icon: String) =
            "sealed class AppTab : Tab { object Home : AppTab() " +
                "{ override val icon get() = Res.drawable.$icon } }"
        app.compilePatch(
            version(
                "two",
                """
                class Mine : Theme()
                interface Named : Tab { val name: String }
                abstract class Late : Tab { abstract override val icon: DrawableResource }
                ${home("other")}
                """,
            )
        )
        fun refused(more: String) = app.compilePatch(version("two", more), expectSuccess = false)
        assertContains(
            refused(home("icon")),
            "gives it to org.jetbrains.compose.resources.Tab.icon",
        )
        // here the class only inherits it, too, but from another class of the app
        val base = "open class Base { open val icon get() = Res.drawable.icon }\n"
        assertContains(refused("${base}class Mine : Base(), Tab"), "is new, but App.kt:")
    }

    @Test
    fun `an image that is only one of the possible values refuses the update`() {
        fun version(icon: String, more: String) =
            app(
                "import androidx.compose.runtime.Composable\n$USE_ALL\n$more",
                accessor("drawable", "icon", icon),
                accessor("drawable", "other", "other"),
            )
        val app = Build(version("one", ""))
        app.compileHost()
        fun refused(value: String) =
            assertContains(
                app.compilePatch(
                    version("two", "fun use(url: String?, any: Any?) = load($value)"),
                    expectSuccess = false,
                ),
                "gives it to org.jetbrains.compose.resources.load, which",
            )
        refused("url ?: Res.drawable.icon")
        refused("if (url != null) url else Res.drawable.icon")
        refused("when (url) { null -> 1; \"a\" -> url; else -> { url.trim(); Res.drawable.icon } }")
        refused("try { url!! } catch (_: Exception) { Res.drawable.icon }")
        refused("Res.drawable.icon as Any")
        refused("if (any is DrawableResource) any else url")
        for (value in
            listOf("url", "any", "url ?: Res.drawable.other", "any is DrawableResource")) app
            .compilePatch(version("two", "fun use(url: String?, any: Any?) = load($value)"))
        // Compose puts this into a variable, because a condition after the first is composable
        fun avatar(icon: String) =
            "@Composable fun Use(url: String?) = Avatar(when { url != null -> url; " +
                "isDark() -> Res.drawable.$icon; else -> Res.drawable.other })"
        assertContains(
            app.compilePatch(version("two", avatar("icon")), expectSuccess = false),
            "gives it to org.jetbrains.compose.resources.Avatar, which",
        )
        app.compilePatch(version("two", avatar("other")))
        fun variable(icon: String) =
            "fun use(url: String?): Int { val model = url ?: Res.drawable.$icon; return load(model) }"
        app.compilePatch(version("two", variable("icon")), expectSuccess = false)
        app.compilePatch(version("two", variable("other")))
        // one of the values is known, and the other one can still be the changed image
        fun shown(use: String) =
            "fun use(any: Any?): Int { val shown = any ?: Res.drawable.other; $use }"
        for (use in
            listOf(
                "return if (shown is DrawableResource) load(shown) else 0",
                "val icon = shown as DrawableResource; return load(icon)",
            )) assertContains(
            app.compilePatch(version("two", shown(use)), expectSuccess = false),
            "gives it to org.jetbrains.compose.resources.load, which",
        )
    }

    /** On its way to the library, the image is only an `Any`. */
    @Test
    fun `an image that somebody keeps as something else refuses the update`() {
        fun version(icon: String, more: String) =
            app(
                "$USE_ALL\nfun <T> show(value: T) = load(value)\n$more",
                accessor("drawable", "icon", icon),
                accessor("drawable", "other", "other"),
            )
        val app = Build(version("one", ""), Build.DEFAULTS)
        app.compileHost()
        val ways =
            listOf(
                "var model: Any = 1\nfun use(): Int { model = IMAGE; return load(model) }",
                "fun use() = show(IMAGE)",
                "fun pick(): Any = IMAGE\nfun use() = load(pick())",
                "class Model(val image: Any)\nfun use() = load(Model(IMAGE).image)",
                "val all by lazy { listOf<Any>(IMAGE) }\nfun use() = load(all.first())",
                "val all = ArrayList<Any>()\nfun use(): Int { all += IMAGE; return load(all.first()) }",
                "fun use() = loadAll(1, IMAGE)",
                "fun use() = loadOf(IMAGE)",
                "class User(val image: Any = IMAGE)\nfun use() = load(User().image)",
                "fun use() = loadAll(*arrayOf<Any>(1, IMAGE))",
                "fun all(): List<Any> = listOf(IMAGE)\nfun use() = loadList(all())",
                "class Own : Mapper { override fun map(): Any = IMAGE }",
                "class Own(val any: Any) : Mapper { override fun map() = any }\nfun use() = Own(IMAGE)",
                "val all: Map<String, Any> by lazy { mapOf(\"a\" to IMAGE, \"b\" to 1) }\nfun use() = load(all[\"a\"])",
                "val all = ArrayList<Any>()\nfun use(): Int { all.addAll(listOf(IMAGE)); return load(all.first()) }",
                "val all = ArrayList<Any>()\nfun use(): Int { all += IMAGE; return load(all[0]) }",
                "fun use() = load((listOf<Any>(1) + listOf(IMAGE)).last())",
            )
        for (way in ways) {
            val messages =
                app.compilePatch(
                    version("two", way.replace("IMAGE", "Res.drawable.icon")),
                    expectSuccess = false,
                )
            assertContains(
                messages,
                "gives it to org.jetbrains.compose.resources.",
                message = way,
            )
            app.compilePatch(version("two", way.replace("IMAGE", "Res.drawable.other")))
        }
        // It still has its type, so whoever gets it is known.
        app.compilePatch(
            version(
                "two",
                "val all by lazy { listOf(Res.drawable.icon) }\nfun use(any: Any) = load(any) + all.size",
            )
        )
    }

    @Test
    fun `a first file for the dark theme is an error in other modules, and the report says so`() {
        fun version(dark: Boolean, light: String = "light", visibility: String = "") =
            app(
                """
                import androidx.compose.runtime.Composable
                val offered = setOf(1, 2)
                $USE_ALL
                """,
                """
                // FILE: icon.kt
                import org.jetbrains.compose.resources.*
                @delegate:ResourceContentHash(${light.hashCode() + if (dark) 1 else 0})
                ${visibility}val Res.drawable.icon: DrawableResource by lazy {
                    DrawableResource("drawable:icon", setOf(
                        ${if (dark) "ResourceItem(setOf(\"dark\"), \"composeResources/sample/drawable-dark/icon.png\", -1, -1)," else ""}
                        ResourceItem(setOf(), "composeResources/sample/drawable/icon.png", -1, -1),
                    ))
                }
                """
                    .trimIndent(),
                *(if (dark)
                    arrayOf(
                        file("drawable-dark/icon.png", "dark"),
                        accessor("drawable", "added", "added"),
                    )
                else emptyArray()),
                // always at the end, because the next file would add a line break to it
                file("drawable/icon.png", light),
            )
        val app = Build(version(dark = false))
        app.compileHost()
        val outside = "note: Res is public, and code outside of this module"
        val report = app.compilePatch(version(dark = true))
        assertContains(report, "$outside fails when it needs the new drawable-dark/icon.png\n")
        assertFalse("shows the old" in report, "the light one has not changed")
        val both = app.compilePatch(version(dark = true, light = "lighter"))
        assertContains(both, "$outside still shows the old drawable/icon.png\n")
        assertContains(both, "$outside fails when it needs the new drawable-dark/icon.png\n")

        val internal = Build(version(dark = false, visibility = "internal "))
        internal.compileHost()
        assertFalse(
            outside in internal.compilePatch(version(dark = true, visibility = "internal "))
        )
    }

    @Test
    fun `an app does not collect every font that it has shown`() {
        fun version(block: String) =
            app(
                composeApp(
                    """
                    fun kept(): Int {
                        val fonts = Class.forName("at.quickme.overdub.templates.ResourceFilesKt").getDeclaredField("fonts")
                        fonts.isAccessible = true
                        return (fonts.get(null) as Collection<*>).size
                    }
                    @Composable fun App() {
                        val first = Font(Res.font.block, androidx.compose.ui.text.font.FontWeight(1))
                        val same = Font(Res.font.block, androidx.compose.ui.text.font.FontWeight(1))
                        for (i in 2..200) Font(Res.font.block, androidx.compose.ui.text.font.FontWeight(i))
                        Text("${'$'}{first === same}")
                        Text("${'$'}{kept()}")
                    }
                    """
                ),
                accessor("font", "block", block),
            )
        val app = Build(version("one"))
        app.compileHost()
        app.compilePatch(version("two"))
        assertContains(app.run(app.host, patched = true), "root[true[], 32[]]")
    }

    @Test
    fun `the manifest of an older Overdub is refused with the reason`() {
        val app = Build(app(USE_ALL, file("files/data.txt", "one")))
        app.compileHost()
        val old =
            app.manifestLines()
                .filter { !it.startsWith("T\t") && !it.startsWith("U\t") }
                .map { if (it.startsWith("V\t")) "V\tkotlin 2.5.0\tplugin 0123" else it }
        app.manifest.writeText((old + "T").joinToString("\n"))
        val messages = app.compilePatch(app(USE_ALL), expectSuccess = false)
        assertContains(messages, "the installed app was built with another toolchain")
        assertContains(messages, "Use the Kotlin and Overdub versions from the store build")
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
