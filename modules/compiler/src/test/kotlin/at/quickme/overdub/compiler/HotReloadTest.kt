package at.quickme.overdub.compiler

import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals

/** Changes a running app several times and looks at its screen after every change. */
class HotReloadTest {
    /** Why changes did not stay. */
    internal val problems = ArrayList<String>()

    @Test
    fun `an edit keeps the state of the function`() {
        val app = { text: String ->
            """
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("$text ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("taps 0", "taps 1", "clicks 1", "clicks 2", "touches 2", "touches 3"),
            screens(app("taps"), app("clicks"), app("touches")),
        )
    }

    @Test
    fun `an edit that was undone keeps the state`() {
        val app = { text: String ->
            """
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("$text ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("a 0", "a 1", "b 1", "b 2", "a 2", "a 3"),
            screens(app("a"), app("b"), app("a")),
        )
    }

    @Test
    fun `functions that read no state, inside of others`() {
        val app = { word: String, title: String ->
            """
            fun word() = "$word"
            @Composable fun Title() { Text("$title") }
            @Composable fun Word() { Text(word()) }
            @Composable fun Counter() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
            }
            @Composable fun Screen() { Title(); Word(); Counter() }
            @Composable fun App() { Screen() }
            """
        }
        assertEquals(
            listOf(
                "a,b,taps 0",
                "a,b,taps 1",
                "a,c,taps 1",
                "a,c,taps 2",
                "d,c,taps 2",
                "d,c,taps 3",
            ),
            screens(app("b", "a"), app("c", "a"), app("c", "d")),
        )
    }

    @Test
    fun `an edit further up in the file moves everything behind it`() {
        val app = { word: String ->
            """
            fun word(n: Int) = "$word ${'$'}n"
            @Composable fun Frame(title: String, content: @Composable () -> Unit) { Text(title); content() }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                Frame("frame") {
                    tap = { taps++ }
                    Text(word(taps))
                }
            }
            """
        }
        assertEquals(
            listOf("frame,a 0", "frame,a 1", "frame,much longer 1", "frame,much longer 2"),
            screens(app("a"), app("much longer")),
        )
    }

    @Test
    fun `constant arguments, which Compose never compares`() {
        val app = { label: String, title: String ->
            """
            @Composable fun Label(text: String) {
                val upper = remember(text) { text.uppercase() }
                Text(upper)
            }
            @Composable fun Counter(start: Int) {
                var taps by remember(start) { mutableStateOf(start) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
            }
            @Composable fun App() {
                Label("$label")
                Counter(5)
                Label("$title")
            }
            """
        }
        assertEquals(
            listOf("A,taps 5,T", "A,taps 6,T", "B,taps 6,T", "B,taps 7,T") +
                listOf("B,taps 7,U", "B,taps 8,U", "A,taps 8,U", "A,taps 9,U") +
                listOf("A,taps 5,T", "A,taps 6,T"),
            // The last one is the installed version. It cannot tell its arguments apart, so its
            // function starts again.
            screens(app("a", "t"), app("b", "t"), app("b", "u"), app("a", "u"), app("a", "t")),
        )
    }

    @Test
    fun `an edited constant of a file or an object keeps the state in the next edits`() {
        val app = { word: String, size: Int ->
            """
            val title = "$word"
            object Theme { val size = $size }
            @Composable fun Show(text: String, size: Int) { Text(text + size) }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Show(title, Theme.size)
                Text("taps ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("a1,taps 0", "a1,taps 1", "b1,taps 1", "b1,taps 2", "c1,taps 2", "c1,taps 3") +
                listOf("c2,taps 3", "c2,taps 4", "c3,taps 4", "c3,taps 5"),
            screens(app("a", 1), app("b", 1), app("c", 1), app("c", 2), app("c", 3)),
        )
    }

    @Test
    fun `other remembered values start again`() {
        val app = { start: Int ->
            """
            @Composable fun App() {
                var taps by remember { mutableStateOf($start) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("taps 0", "taps 1", "taps 10", "taps 11"),
            screens(app(0), app(10)),
        )
    }

    /**
     * Like `UIKitView` and `AndroidView`, which are not there on the JVM. In machine code Compose
     * does not remember a lambda without captured values, and neither does it here.
     */
    @Test
    fun `another factory makes the native view again`() {
        val app = { view: String, title: String ->
            """
            @Composable fun NativeView(factory: () -> String, title: String) {
                val view = remember { factory() }
                Text(view + title)
            }
            @Composable fun Map() { NativeView(factory = @DontMemoize { "$view" }, title = "$title") }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Map()
                Text("taps ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("a!,taps 0", "a!,taps 1", "a?,taps 1", "a?,taps 2", "b?,taps 2", "b?,taps 3"),
            screens(app("a", "!"), app("a", "?"), app("b", "?")),
        )
    }

    @Test
    fun `one more remembered value starts only this function again`() {
        val app = { more: String ->
            """
            @Composable fun Row() {
                $more
                val own = remember { Any().hashCode() != 0 }
                Text("row ${'$'}own")
            }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                Row()
            }
            """
        }
        assertEquals(
            listOf(
                "taps 0,row true",
                "taps 1,row true",
                "taps 1,new,row true",
                "taps 2,new,row true",
            ),
            screens(app(""), app("val x = remember { \"new\" }; Text(x)")),
        )
    }

    @Test
    fun `functions and values that a composable uses`() {
        val app = { word: String, number: Int ->
            """
            val number = $number
            fun word() = "$word"
            object Theme { val color get() = word() + number }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text(Theme.color + " ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("red1 0", "red1 1", "blue1 1", "blue1 2", "blue2 2", "blue2 3"),
            screens(app("red", 1), app("blue", 1), app("blue", 2)),
        )
    }

    @Test
    fun `an edit refreshes pure static values computed through a helper`() {
        // The dependent property precedes the one it reads in the compiler's file order.
        fun app(word: String) =
            source(
                """
                val title = "[" + ${if (word == "two") "label" else "welcome"} + "]"
                @Composable fun App() { Text(title) }
                """
            ) +
                """
                // FILE: Z.kt
                fun word() = "$word"
                fun greeting() = word() + "!"
                val welcome = greeting()
                ${if (word == "two") "val label = welcome" else ""}
            """
        assertEquals(
            listOf("[one!]", "[one!]", "[two!]", "[two!]", "[one!]", "[one!]"),
            screensOf(app("one"), app("two"), app("one")),
        )
    }

    @Test
    fun `state behind an edit further up in the function`() {
        val app = { top: String ->
            """
            @Composable fun Counter() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
            }
            @Composable fun App() {
                Text($top)
                if (Store.count == 0) { Counter() } else Text("no")
            }
            """
        }
        assertEquals(
            listOf("a,taps 0", "a,taps 1", "a longer text,taps 1", "a longer text,taps 2"),
            screens(app("\"a\""), app("\"a \" + \"longer \" + \"text\"")),
        )
    }

    @Test
    fun `a click handler of an old update calls the newest functions`() {
        val app = { text: String, step: Int ->
            """
            object Total { var value by mutableStateOf(0) }
            fun step() { Total.value += $step }
            @Composable fun App() {
                val handler = remember { if ("$text".isEmpty()) ({}) else ({ step() }) }
                tap = handler
                Text("$text ${'$'}{Total.value}")
            }
            """
        }
        assertEquals(
            listOf("a 0", "a 1", "b 1", "b 11", "b 11", "b 111"),
            screens(app("a", 1), app("b", 10), app("b", 100)),
        )
    }

    @Test
    fun `the first content in a file keeps the state of the screen`() {
        val app = { more: String, text: String ->
            source(
                """
                @Composable fun Frame(content: @Composable () -> Unit) { content() }
                fun named(`${'$'}composer`: Any?, `${'$'}changed`: Boolean) = `${'$'}changed`
                @Composable fun App() {
                    var taps by remember { mutableStateOf(0) }
                    tap = { taps++ }
                    Text(cache() + " ${'$'}taps")
                    if (named(null, true or (taps > 0))) Part()
                }
                """
            ) +
                """
                // FILE: Part.kt
                package sample
                import androidx.compose.runtime.*
                @Composable fun Part() { $more }
                // FILE: Cache.kt
                package androidx.compose.runtime
                fun cache() = "$text" // not the one that remembers values
                """
                    .trimIndent()
                    .let { "\n$it" }
        }
        val more = "Frame { Text(\"new\") }"
        assertEquals(
            listOf("a 0", "a 1", "a 1,new", "a 2,new", "b 2,new", "b 3,new"),
            screensOf(app("", "a"), app(more, "a"), app(more, "b")),
        )
    }

    @Test
    fun `a composition inside of the composition`() {
        val app = { text: String ->
            """
            @Composable fun Row() { Text("$text") }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                Nested { Row() }
            }
            """
        }
        assertEquals(
            listOf("taps 0,a", "taps 1,a", "taps 1,b", "taps 2,b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `a class that an update replaces starts the screen again`() {
        val app = { type: String, value: String ->
            """
            class Item(val name: $type)
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                val item = remember { Item($value) }
                tap = { taps++ }
                Text("${'$'}{item.name} ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("a 0", "a 1", "7 0", "7 1", "8 0", "8 1"),
            screens(app("String", "\"a\""), app("Int", "7"), app("Int", "8")),
        )
    }

    @Test
    fun `edits in several modules keep the state`() {
        val app = { word: String, count: String, label: String ->
            """
            // MODULE: core
            $NODES
            var tap: () -> Unit = {}
            fun word() = "$word"
            fun greeting() = word()
            fun defaultText(text: String = word()) = text
            val original = word()
            @Composable fun Counter(label: String) {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text(label + "$count" + taps)
            }
            // MODULE: badge(only core)
            val welcome = greeting()
            val fromDefault = defaultText()
            val copied = original
            @Composable fun Title(suffix: String) { Text(word() + suffix) }
            fun bridge() = word()
            // MODULE: feature(badge)
            val indirect = bridge()
            // MODULE: app(feature, badge, core)
            val suffix = welcome + fromDefault + copied + indirect
            @Composable fun App() { Title(suffix); Counter("$label") }
            $SESSION
            """
        }
        val versions = listOf(app("a", " ", "taps"), app("b", " ", "taps"), app("b", ": ", "taps"))
        val installed = Modules(versions[0])
        installed.compileHost()
        val updates =
            (versions.drop(1) + app("b", ": ", "clicks")).map {
                installed.compileUpdate(it, mode = "dev")
                installed.update.readBytes()
            }
        assertEquals(
            listOf("aaaaa,taps 0", "aaaaa,taps 1", "bbbbb,taps 1", "bbbbb,taps 2") +
                listOf("bbbbb,taps: 2", "bbbbb,taps: 3", "bbbbb,clicks: 3", "bbbbb,clicks: 4"),
            screens(installed.loader(installed.host), updates),
        )
    }

    @Test
    fun `a changed image of another module keeps the state`() {
        val app = { icon: String ->
            listOf(
                    "// PLAIN: lib",
                    SmallResources.filesOf(),
                    "// MODULE: ui(lib)\nimport org.jetbrains.compose.resources.*",
                    NODES,
                    "var tap: () -> Unit = {}",
                    "// FILE: Res.kt\n${SmallResources.RES}",
                    SmallResources.accessor("drawable", "icon", icon),
                    "// MODULE: app(ui, lib)\nimport org.jetbrains.compose.resources.*",
                    """
                    @Composable fun App() {
                        var taps by remember { mutableStateOf(0) }
                        tap = { taps++ }
                        Text((painterResource(Res.drawable.icon) as Picture).text)
                        Text("taps ${'$'}taps")
                    }
                    """,
                    SESSION,
                )
                .joinToString("\n")
        }
        val installed = Modules(app("sun"))
        installed.compileHost()
        val updates =
            listOf("moon", "sun").map {
                installed.compileUpdate(app(it), mode = "dev")
                installed.update.readBytes()
            }
        assertEquals(
            listOf("sun,taps 0", "sun,taps 1", "moon,taps 1", "moon,taps 2") +
                listOf("sun,taps 2", "sun,taps 3"),
            screens(installed.loader(installed.host), updates),
        )
    }

    @Test
    fun `a changed image and text, without a change in the functions that show them`() {
        val app = { icon: String, title: String ->
            SmallResources.app(
                source(
                    """
                    @Composable fun Icon(resource: DrawableResource) { Text((painterResource(resource) as Picture).text) }
                    @Composable fun App() {
                        var taps by remember { mutableStateOf(0) }
                        tap = { taps++ }
                        Icon(Res.drawable.icon)
                        Text(stringResource(Res.string.title))
                        Text("taps ${'$'}taps")
                    }
                    """
                ),
                SmallResources.accessor("drawable", "icon", icon),
                SmallResources.text("title", title),
            )
        }
        assertEquals(
            listOf("sun,day,taps 0", "sun,day,taps 1", "moon,day,taps 1", "moon,day,taps 2") +
                listOf(
                    "star,night,taps 2",
                    "star,night,taps 3",
                    "sun,day,taps 3",
                    "sun,day,taps 4",
                ),
            screensOf(
                app("sun", "day"),
                app("moon", "day"),
                app("star", "night"),
                app("sun", "day"),
            ),
        )
    }

    @Test
    fun `a screen that crashed is drawn again once an edit repairs it`() {
        assertEquals(
            listOf("home", "page", "page", "home", "repaired", "page"),
            screens(
                pages("""Text("home")"""),
                pages("""error("broken")"""),
                pages("""Text("repaired")"""),
            ),
        )
    }

    @Test
    fun `a screen that crashed is drawn again if the repair remembers something else`() {
        assertEquals(
            listOf("home", "page", "page", "home", "repaired", "page"),
            screens(
                pages("""Text("home")"""),
                pages("""error("broken")"""),
                pages("""Text(remember { "repaired" })"""),
            ),
        )
    }

    @Test
    fun `an edit that crashes at once leaves the version before it`() {
        val app = { body: String ->
            """
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Part()
                Text("taps ${'$'}taps")
            }
            @Composable fun Part() { $body }
            """
        }
        assertEquals(
            listOf("a,taps 0", "a,taps 1", "a,taps 1", "a,taps 2", "b,taps 2", "b,taps 3"),
            screens(app("""Text("a")"""), app("""error("broken")"""), app("""Text("b")""")),
        )
    }

    @Test
    fun `a crash after a refused edit or after two edits with the same mistake`() {
        val app = { name: String, broken: Int ->
            """
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text(if (taps == $broken) error("broken") else "$name ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("a 0", "a 1", "b 1", "b 2", "b 2", "a 3"),
            screens(app("a", -1), app("b", 3), app("c", 2)),
        )
        assertEquals(
            listOf("a 0", "a 1", "b 1", "b 2", "c 2", "a 3", "d 3", "d 4"),
            screens(app("a", -1), app("b", 3), app("c", 3), app("d", -1)),
        )
    }

    @Test
    fun `a mistake in every version, in content that the layout composes`() {
        val app = { name: String ->
            """
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Late { Part(taps) }
            }
            @Composable fun Part(taps: Int) = Text(if (taps == 2) error("broken") else $name + " ${'$'}taps")
            """
        }
        assertEquals(
            listOf("a 0", "a 1", "b 1", "a 0", "c 0", "c 1"),
            screens(app("\"a\""), app("\"b\""), app("""remember { "c" }""")),
        )
    }

    @Test
    fun `more saved values in a function`() {
        val app = { more: String ->
            pages(
                """
                val nav = androidx.compose.runtime.saveable.rememberSaveable(saver = androidx.compose.runtime.saveable.listSaver<Nav, String>({ listOf(it.at) }, { Nav(it[0]) })) { Nav("start") }
                $more
                Text(nav.at)
                """
            )
        }
        val more =
            """
            val isOpen = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
            val inner = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            Text(if (isOpen.value) "open" else "new")
            """
        assertEquals(
            listOf("start", "page", "page", "new,start", "new,start", "page", "page", "new,start"),
            screens(app(""), app(more), app(more), app(more)),
        )
        // The version without them takes the first saved value and leaves the others, which then
        // come back in the wrong places.
        assertEquals(
            listOf("start", "page", "page", "new,start", "new,start", "page", "page", "start") +
                listOf("new,start", "page"),
            screens(app(""), app(more), app(more), app(""), app(more)),
        )
    }

    /** A page over the main screen, which is disposed meanwhile and keeps its saved values. */
    private fun pages(home: String) =
        """
        class Nav(val at: String)
        @Composable fun App() {
            var isPage by remember { mutableStateOf(false) }
            tap = { isPage = !isPage }
            val screens = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (isPage) Text("page") else screens.SaveableStateProvider("home") { Home() }
        }
        @Composable fun Home() {
            $home
        }
        // An update can only call what the installed app calls somewhere.
        @Composable fun Unused() = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
        """

    /** What every version shows at first and after one tap, all in the same process. */
    internal fun screens(vararg versions: String): List<String> =
        screensOf(*versions.map(::source).toTypedArray())

    private fun screensOf(vararg versions: String): List<String> {
        val app = Build(versions[0])
        app.compileHost()
        val updates =
            versions.drop(1).map { version ->
                app.compilePatch(version, mode = "dev")
                app.patch.readBytes()
            }
        return screens(Compiler.classLoader(app.host), updates)
    }

    internal fun screens(app: URLClassLoader, updates: List<ByteArray>): List<String> =
        app.use { loader ->
            @Suppress("UNCHECKED_CAST")
            loader
                .loadClass("sample.AppKt")
                .getMethod("screens", List::class.java, MutableList::class.java)
                .invoke(null, updates, problems) as List<String>
        }

    internal companion object {
        /** The part of an app that shows Compose as text. */
        val NODES = composeApp("").substringBefore("fun result()")

        fun source(ui: String) = composeApp(ui) + "\nvar tap: () -> Unit = {}\n" + SESSION

        const val SESSION =
            """
            @Composable fun Nested(content: @Composable () -> Unit) {
                val context = rememberCompositionContext()
                val node = remember { Node() }
                ComposeNode<Node, NodeApplier>({ node }) { set(Unit) { text = "nested" } }
                val inner = remember { Composition(NodeApplier(node), context).also { it.setContent { content() } } }
                DisposableEffect(Unit) { onDispose { inner.dispose() } }
            }
            val layouts = LinkedHashMap<Any, () -> Unit>()
            // Like SubcomposeLayout, and with that Scaffold and LazyColumn.
            @Composable fun Late(content: @Composable () -> Unit) {
                val context = rememberCompositionContext()
                val node = remember { Node() }
                ComposeNode<Node, NodeApplier>({ node }) { set(Unit) { text = "nested" } }
                val inner = remember { Composition(NodeApplier(node), context) }
                SideEffect { layouts[inner] = { inner.setContent(content) } }
                DisposableEffect(Unit) { onDispose { layouts.remove(inner); inner.dispose() } }
            }
            fun Node.texts(): List<String> = (if (text in setOf("root", "nested")) emptyList() else listOf(text)) + children.flatMap { it.texts() }

            fun screens(updates: List<ByteArray>, problems: MutableList<String>): List<String> = runBlocking {
                val clock = BroadcastFrameClock()
                val root = Node()
                val recomposer = Recomposer(coroutineContext + clock)
                val job = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
                var start by mutableStateOf(0)
                lateinit var reloader: at.quickme.overdub.dev.HotReloader
                val outer = Composition(NodeApplier(root), recomposer)
                outer.setContent {
                    reloader = at.quickme.overdub.dev.rememberHotReloader(Host) { start++ }
                    key(start) { App() }
                }
                var time = 0L
                // Going back after a crash takes a few more than a change.
                suspend fun frames() = repeat(16) {
                    Snapshot.sendApplyNotifications()
                    yield()
                    clock.sendFrame(++time)
                    yield()
                    val now = layouts.values.toList()
                    layouts.clear()
                    now.forEach { it() }
                    yield()
                }
                val screens = ArrayList<String>()
                suspend fun look() {
                    frames()
                    screens += root.texts().joinToString(",")
                    tap()
                    frames()
                    screens += root.texts().joinToString(",")
                }
                val watching = launch(clock) { reloader.watch {} }
                look()
                for (update in updates) {
                    val showing = launch(clock) {
                        try { reloader.show(at.quickme.overdub.Overdub.parse(update, Host)) }
                        catch (e: at.quickme.overdub.dev.CrashedChange) { problems += e.message!! }
                    }
                    var waited = 0
                    while (!showing.isCompleted) { frames(); check(++waited < 50) { "the update never finished after ${'$'}screens" } }
                    look()
                }
                watching.cancel()
                outer.dispose()
                recomposer.cancel()
                job.join()
                screens
            }
            """
    }
}
