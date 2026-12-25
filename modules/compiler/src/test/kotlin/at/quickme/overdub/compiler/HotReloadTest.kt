package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/** Changes a running app several times and looks at its screen after every change. */
class HotReloadTest {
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
    fun `a remembered lambda uses a changed value and a changed function`() {
        val app = { word: String, sign: String ->
            """
            val said = mutableStateOf("")
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                val word = "$word"
                fun sign() = "$sign"
                val length = word.length + taps // Compose watches it, and it stays the same
                fun say() { said.value = (word + sign()).take(length + 2) }
                SideEffect(::say)
                Text("${'$'}{said.value} ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("a! 0", "a! 1", "b! 0", "b! 1", "b? 0", "b? 1", "a! 0", "a! 1"),
            screens(app("a", "!"), app("b", "!"), app("b", "?"), app("a", "!")),
        )
    }

    @Test
    fun `a changed text and a changed lambda in the content of another function`() {
        val app = { text: String, word: String ->
            """
            val said = mutableStateOf("")
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Frame {
                    Text("$text")
                    SideEffect { said.value = "$word" }
                }
                Text("${'$'}{said.value} ${'$'}taps")
            }
            """
        }
        assertEquals(
            listOf("x,a 0", "x,a 1", "y,a 1", "y,a 2", "y,b 0", "y,b 1", "x,a 0", "x,a 1"),
            screens(app("x", "a"), app("y", "a"), app("y", "b"), app("x", "a")),
        )
    }

    @Test
    fun `a remembered lambda uses a changed text in content that was moved out`() {
        val app = { text: String ->
            """
            @Composable fun App() {
                var shown by remember { mutableStateOf<(@Composable () -> Unit)?>(null) }
                val body: @Composable () -> Unit = { Text("$text") }
                tap = { shown = body }
                Text("app")
                shown?.invoke()
            }
            """
        }
        assertEquals(
            listOf("app", "app,a", "app", "app,b", "app", "app,a"),
            screens(app("a"), app("b"), app("a")),
        )
    }

    @Test
    fun `a remembered lambda uses a changed local class`() {
        val app = { word: String ->
            """
            val said = mutableStateOf("")
            @Composable fun App() {
                class Action { init { said.value = "$word" } }
                tap = { Action() }
                Text("said ${'$'}{said.value}")
            }
            """
        }
        assertEquals(
            listOf("said ", "said a", "said a", "said b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `new content of another function keeps the state of the screen`() {
        val app = { more: String, text: String ->
            """
            fun cache() = "$text" // not the one of Compose
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun Part() { $more }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text(cache() + " ${'$'}taps")
                Part()
            }
            """
        }
        val more = "Frame { Text(\"new\") }"
        assertEquals(
            listOf("a 0", "a 1", "a 1,new", "a 2,new", "b 2,new", "b 3,new"),
            screens(app("", "a"), app(more, "a"), app(more, "b")),
        )
    }

    @Test
    fun `remembered lambdas that are not written there directly`() {
        val app = { word: String ->
            """
            val said = mutableStateOf("")
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() {
                val body = remember { @Composable { Text("$word") } }
                val word = "$word"
                tap = remember { val copy = word; { said.value = copy } }
                Text("said ${'$'}{said.value}")
                Frame(body)
            }
            """
        }
        assertEquals(
            listOf("said ,a", "said a,a", "said a,b", "said b,b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `content in an object`() {
        val app = { text: String ->
            """
            object Contents { val content: @Composable () -> Unit = { Text("$text") } }
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                Frame(Contents.content)
            }
            """
        }
        assertEquals(
            listOf("taps 0,a", "taps 1,a", "taps 1,b", "taps 2,b", "taps 2,c", "taps 3,c"),
            screens(app("a"), app("b"), app("c")),
        )
    }

    @Test
    fun `remembered values and a click handler inside of content in an object`() {
        val app = { word: String ->
            """
            val said = mutableStateOf("")
            object Contents {
                val content: @Composable () -> Unit = {
                    val word = "$word"
                    tap = { said.value = word }
                    Text(remember { "$word" } + said.value)
                    if (said.value == "never") Contents.content()
                }
            }
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun App() { Frame(Contents.content) }
            """
        }
        assertEquals(listOf("a", "aa", "ba", "bb"), screens(app("a"), app("b")))
    }

    @Test
    fun `new content in an object keeps the state of the screen`() {
        val app = { content: String, use: String ->
            """
            object Contents { $content }
            @Composable fun Frame(content: @Composable () -> Unit) { content() }
            @Composable fun Part() { $use }
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                Part()
            }
            """
        }
        val content = { text: String ->
            "val content: @Composable () -> Unit = { Text(\"$text\") }"
        }
        assertEquals(
            listOf("taps 0", "taps 1", "taps 1,b", "taps 2,b", "taps 2,c", "taps 3,c"),
            screens(
                app("", ""),
                app(content("b"), "Frame(Contents.content)"),
                app(content("c"), "Frame(Contents.content)"),
            ),
        )
    }

    @Test
    fun `changed content next to a constant argument`() {
        val app = { text: String ->
            """
            @Composable fun Frame(start: Int, content: @Composable () -> Unit) {
                var taps by remember(start) { mutableStateOf(start) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                content()
            }
            @Composable fun App() { Frame(0) { Text("$text") } }
            """
        }
        assertEquals(
            listOf("taps 0,a", "taps 1,a", "taps 1,b", "taps 2,b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `changed content next to an argument that is passed on`() {
        val app = { text: String ->
            """
            @Composable fun Frame(title: String, content: @Composable () -> Unit) {
                var taps by remember(title) { mutableStateOf(0) }
                tap = { taps++ }
                Text("${'$'}title ${'$'}taps")
                val shown = remember(content) { content }
                shown()
            }
            @Composable fun Screen(title: String) { Frame(title) { Text("$text") } }
            @Composable fun App() { Screen("title") }
            """
        }
        assertEquals(
            listOf("title 0,a", "title 1,a", "title 1,b", "title 2,b"),
            screens(app("a"), app("b")),
        )
    }

    @Test
    fun `the first content in a file keeps the state of the screen`() {
        val app = { more: String, text: String ->
            source(
                """
                @Composable fun Frame(content: @Composable () -> Unit) { content() }
                @Composable fun App() {
                    var taps by remember { mutableStateOf(0) }
                    tap = { taps++ }
                    Text(cache() + " ${'$'}taps")
                    Part()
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
    fun `undoing the removal of a call keeps the state`() {
        val app = { more: String ->
            """
            @Composable fun App() {
                var taps by remember { mutableStateOf(0) }
                tap = { taps++ }
                Text("taps ${'$'}taps")
                $more
            }
            """
        }
        val more = "Text(\"more\")"
        assertEquals(
            listOf("taps 0,more", "taps 1,more", "taps 1", "taps 2", "taps 2,more", "taps 3,more"),
            screens(app(more), app(""), app(more)),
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

    /** What every version shows at first and after one tap, all in the same process. */
    private fun screens(vararg versions: String): List<String> =
        screensOf(*versions.map(::source).toTypedArray())

    private fun screensOf(vararg versions: String): List<String> {
        val app = Build(versions[0])
        app.compileHost()
        val updates =
            versions.drop(1).map { version ->
                app.compilePatch(version, mode = "dev")
                app.patch.readBytes()
            }
        return Compiler.classLoader(app.host).use { loader ->
            @Suppress("UNCHECKED_CAST")
            loader
                .loadClass("sample.AppKt")
                .getMethod("screens", List::class.java)
                .invoke(
                    null,
                    updates,
                ) as List<String>
        }
    }

    private fun source(ui: String) = composeApp(ui) + SESSION

    private companion object {
        const val SESSION =
            """
            var tap: () -> Unit = {}
            @Composable fun Nested(content: @Composable () -> Unit) {
                val context = rememberCompositionContext()
                val node = remember { Node() }
                ComposeNode<Node, NodeApplier>({ node }) { set(Unit) { text = "nested" } }
                val inner = remember { Composition(NodeApplier(node), context).also { it.setContent { content() } } }
                DisposableEffect(Unit) { onDispose { inner.dispose() } }
            }
            fun Node.texts(): List<String> = (if (text in setOf("root", "nested")) emptyList() else listOf(text)) + children.flatMap { it.texts() }

            fun screens(updates: List<ByteArray>): List<String> = runBlocking {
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
                suspend fun frames() = repeat(4) {
                    Snapshot.sendApplyNotifications()
                    yield()
                    clock.sendFrame(++time)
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
                look()
                for (update in updates) {
                    val showing = launch(clock) { reloader.show(at.quickme.overdub.Overdub.parse(update, Host)) }
                    while (!showing.isCompleted) frames()
                    look()
                }
                outer.dispose()
                recomposer.cancel()
                job.join()
                screens
            }
            """
    }
}
