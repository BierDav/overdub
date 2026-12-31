package at.quickme.overdub.compiler

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** What an update says about edits that the running app does not show. */
class LaterTest {
    private fun notes(report: String) =
        report
            .lines()
            .filter { it.startsWith("later: ") }
            .map { it.removePrefix("later: ").split("\t") }
            .distinct() // the compiler also prints the report

    /** The kinds and names, without the routes, which are always there. */
    private fun String.named() =
        notes(this).filter { it[0] != "routes" && it[1] != "" }.map { "${it[0]} ${it[1]}" }.sorted()

    private fun check(vararg edits: Pair<Pair<String, String>, List<String>>) {
        val app = Build(SOURCE)
        app.compileHost()
        val found = edits.map { (edit, _) ->
            check(SOURCE.split(edit.first).size == 2) { "not once: ${edit.first}" }
            app.compilePatch(SOURCE.replace(edit.first, edit.second), mode = "dev").named()
        }
        assertEquals(
            edits.joinToString("\n") { (edit, expected) -> "${edit.second}: $expected" },
            edits.zip(found).joinToString("\n") { (e, f) -> "${e.first.second}: $f" },
        )
    }

    @Test
    fun `code that runs only at the start`() =
        check(
            ("\"main 1\"" to "\"main 2\"") to listOf("start main"),
            ("\"setup 1\"" to "\"setup 2\"") to listOf("start setup"),
            ("\"deep 1\"" to "\"deep 2\"") to listOf("start deep"),
            ("\"frame 1\"" to "\"frame 2\"") to listOf("used MainViewController"),
            ("\"object 1\"" to "\"object 2\"") to listOf("used Registry"),
            ("\"register 1\"" to "\"register 2\"") to listOf("used register"),
            ("\"companion 1\"" to "\"companion 2\"") to listOf("used Shop"),
        )

    @Test
    fun `code that also runs later`() =
        check(
            ("\"both 1\"" to "\"both 2\"") to emptyList(),
            ("\"click 1\"" to "\"click 2\"") to emptyList(),
            ("\"handed 1\"" to "\"handed 2\"") to emptyList(),
            ("\"looped 1\"" to "\"looped 2\"") to emptyList(),
            ("\"screen 1\"" to "\"screen 2\"") to emptyList(),
        )

    @Test
    fun `start values that stay`() =
        check(
            ("mutableStateOf(\"title 1\")" to "mutableStateOf(\"title 2\")") to
                listOf("used title"),
            ("\"list 1\"" to "\"list 2\"") to listOf("used list"),
            // These get their new value at once.
            ("\"constant 1\"" to "\"constant 2\"") to emptyList(),
            ("\"variable 1\"" to "\"variable 2\"") to emptyList(),
        )

    @Test
    fun `a variable with a constant value shows the new one`() {
        fun app(word: String) =
            """
            var title = "$word"
            @Composable fun App() { Text(title) }
            """
        val screens = HotReloadTest().screens(app("a"), app("b"), app("c"))
        assertEquals(listOf("a", "b", "c"), screens.distinct())
    }

    @Test
    fun `nothing is old above a function without a group that takes more places`() {
        fun app(word: String, more: String = "") =
            """
            class Holder(val text: String) { var taps = 0 }
            fun held() = "$word"
            @Composable fun rememberLine(): String { $more return remember { "x" } }
            @Composable fun App() { Text(remember { Holder(held()) }.text); Text(rememberLine()) }
            """
        val more = "remember { 1 };"
        fun check(note: String, shown: String, vararg saves: String) {
            val installed = Build(HotReloadTest.source(app("a")))
            installed.compileHost()
            val notes = saves.map {
                installed.compilePatch(HotReloadTest.source(it), mode = "dev").named()
            }
            assertEquals(listOf(note), notes.last())
            assertEquals(shown, HotReloadTest().screens(app("a"), *saves).last())
        }
        // The places of rememberLine are in the group of App, which starts anew.
        check("-state App", "b,x", app("b"), app("b", more))
        // Nobody has seen how many there were, so App goes on.
        check("state App", "a,x", app("b", more))
    }

    @Test
    fun `a function that is new remembers nothing old`() {
        fun app(more: String = "", use: String = "") =
            composeApp("$more\n@Composable fun App() { Text(\"x\"); $use }")
        val app = Build(app())
        app.compileHost()
        for (word in listOf("a", "b")) {
            val more =
                """
                fun initial() = "$word"
                @Composable fun NewScreen() { val s = remember { mutableStateOf(initial()) }; Text(s.value) }
                """
            val report = app.compilePatch(app(more, "NewScreen()"), mode = "dev")
            assertEquals(emptyList(), report.named())
        }
    }

    @Test
    fun `content without a name`() {
        fun app(word: String) =
            composeApp(
                """
                class Holder(val text: String) { var taps = 0 }
                fun held() = "$word"
                @Composable fun Frame(content: @Composable () -> Unit) { content() }
                @Composable fun App() { Frame { Text(remember { Holder(held()) }.text) } }
                """
            )
        val app = Build(app("a"))
        app.compileHost()
        assertEquals(listOf("state App.kt"), app.compilePatch(app("b"), mode = "dev").named())
    }

    @Test
    fun `objects of a view model`() =
        check(
            ("\"field 1\"" to "\"field 2\"") to listOf("viewModel Model"),
            ("\"block 1\"" to "\"block 2\"") to listOf("viewModel Model"),
            ("\"method 1\"" to "\"method 2\"") to emptyList(),
        )

    @Test
    fun `an object that a function remembers`() =
        check(
            ("\"held 1\"" to "\"held 2\"") to listOf("state App"),
            ("\"text 1\"" to "\"text 2\"") to emptyList(),
        )

    @Test
    fun `routes have a hash of their own`() {
        val app = Build(SOURCE)
        app.compileHost()
        fun routes(source: String) =
            notes(app.compilePatch(source, mode = "dev")).filter { it[0] == "routes" }
        val before = routes(SOURCE.replace("\"text 1\"", "\"text 2\""))
        assertEquals(listOf("App"), before.map { it[1] })
        assertEquals(before, routes(SOURCE.replace("\"text 1\"", "\"text 3\"")))
        assertEquals(before, routes(SOURCE.replace("\"tapped 1\"", "\"tapped 2\"")))
        assertEquals(before, routes(SOURCE.replace("\"target 1\"", "\"target 2\"")))
        val other = SOURCE.replace("\"details\"", "\"x\"").replace("\"settings\"", "\"details\"")
        assertEquals(before, routes(other.replace("\"x\"", "\"settings\"")), "another order")
        val after = routes(SOURCE.replace("\"details\"", "\"more\""))
        assertEquals(1, (after - before.toSet()).size)
    }

    @Test
    fun `every edit has a hash of its own`() {
        val app = Build(SOURCE)
        app.compileHost()
        fun edit(source: String) = notes(app.compilePatch(source, mode = "dev"))
        val first = SOURCE.replace("\"setup 1\"", "\"setup 2\"")
        val note = edit(first).single { it[0] == "start" }
        // The next save is about something else, so the note is still the same one.
        assertEquals(
            note,
            edit(first.replace("\"text 1\"", "\"text 2\"")).single { it[0] == "start" },
        )
        val second = edit(SOURCE.replace("\"setup 1\"", "\"setup 3\"")).single { it[0] == "start" }
        assertEquals(note.take(2), second.take(2))
        assertEquals(false, note == second)
    }

    @Test
    fun `an update for a store build has no notes`() {
        val app = Build(SOURCE)
        app.compileHost()
        val report = app.compilePatch(SOURCE.replace("\"setup 1\"", "\"setup 2\""))
        assertEquals(emptyList(), notes(report))
    }

    @Test
    fun `a partial comparison says the same`() {
        val app = Build(SOURCE)
        val cache = File(app.host.parentFile, "cache").apply { mkdirs() }
        val report = File(cache, "report")
        app.compileHost()
        fun compare(code: String, vararg options: Pair<String, String>) =
            app.compile(
                File(cache, "classes"),
                "manifest" to app.manifest.path,
                "mode" to "dev",
                "comparison" to cache.path,
                "refreshed" to File(cache, "refreshed").path,
                "contents" to File(cache, "contents").apply { writeText("") }.path,
                "out" to app.patch.path,
                "report" to report.path,
                *options,
                source = code,
            )
        compare(SOURCE)
        val all =
            mapOf(
                "setup" to listOf("start setup"),
                "held" to listOf("state App"),
                "text" to emptyList(),
            )
        for ((edit, expected) in all) {
            val merged = File(cache, "merged").apply { delete() }
            val code = SOURCE.replace("\"$edit 1\"", "\"$edit 2\"")
            compare(code, "subset" to app.host.path)
            assertEquals(true, merged.exists(), "$edit was not merged")
            assertEquals(expected, report.readText().named())
            assertEquals(notes(app.compilePatch(code, mode = "dev")), notes(report.readText()))
        }
    }

    @Test
    fun `callers in another module count`() {
        val source =
            """
            // MODULE: core()
            fun setup() = println("setup 1")
            fun both() = println("both 1")
            // MODULE: app(core)
            fun main() { setup(); both() }
            fun later() = both()
            fun result() = "ok"
            """
        val app = Modules(source)
        app.compileHost()
        fun edit(word: String) =
            app.compileUpdate(source.replace("\"$word 1\"", "\"$word 2\""), mode = "dev").named()
        assertEquals(listOf("start setup"), edit("setup"))
        assertEquals(emptyList(), edit("both"))
    }

    @Test
    fun `a value that is remembered in content of another module`() {
        fun version(word: String, line: String = "x", more: String = "") =
            """
            // MODULE: core
            ${HotReloadTest.NODES}
            var tap: () -> Unit = {}
            fun word() = "$word"
            // MODULE: library(api core)
            @Composable fun Tap(onTap: () -> String) {
                val shown = remember { mutableStateOf("-") }
                SideEffect { tap = { shown.value = onTap() } }
                Text(shown.value)
            }
            val header: @Composable () -> Unit = { Text(remember { word() }); Text("$line") }
            $more
            // Whoever taps gets the new one.
            val button: @Composable () -> Unit = { Tap { word() } }
            @Composable fun Library() { button() }
            // MODULE: app(core, library)
            @Composable fun App() { header(); Library(); Text(word()) }
            ${HotReloadTest.SESSION}
            """
        val app = Modules(version("a"))
        app.compileHost()
        fun check(changed: String, notes: List<String>, vararg screens: String) {
            assertEquals(notes, app.compileUpdate(changed, mode = "dev").named())
            // It says what is true.
            val shown =
                HotReloadTest().screens(app.loader(app.host), listOf(app.update.readBytes()))
            assertEquals(screens.toList(), shown.drop(2))
        }
        check(version("b"), listOf("state header"), "a,x,a,b", "a,x,b,b")
        check(version("b", "y"), listOf("state header"), "a,y,a,b", "a,y,b,b")
        // What is new has not remembered anything.
        val more =
            "fun more() = 1\nval footer: @Composable () -> Unit = { Text(remember { more() }.toString()) }"
        check(version("b", more = more), listOf("state header"), "a,x,a,b", "a,x,b,b")
    }

    @Test
    fun `nothing is old in a function that starts anew`() {
        fun app(word: String, more: String = "", type: String = "Any") =
            composeApp(
                """
                open class Base
                class Holder(val text: String) { var taps = 0 }
                class Other : $type()
                fun held() = "$word"
                @Composable fun Child() { Text(remember { Holder(held()) }.text) }
                @Composable fun App() { $more Child(); Text(Other().toString().take(0)) }
                """
            )
        val app = Build(app("a"))
        app.compileHost()
        fun update(changed: String) = app.compilePatch(changed, mode = "dev").named()
        assertEquals(listOf("state Child"), update(app("b")))
        // The command line still hears of it, so that it does not come back as a new one.
        assertEquals(listOf("-state Child"), update(app("b", "remember { 1 };")))
        assertEquals(listOf("-state Child"), update(app("b", type = "Base")))
    }

    private companion object {
        val SOURCE =
            "import androidx.navigation.composable\n" +
                composeApp(
                    """
                fun deep() = println("deep 1")
                fun setup() { println("setup 1"); deep() }
                fun both() = println("both 1")
                fun click() = println("click 1")
                val navigation = androidx.navigation.NavController()
                fun open() = navigation.navigate("target 1")
                var tap = {}
                fun handed() = println("handed 1")
                fun looped() = println("looped 1")
                fun run(block: () -> Unit) = block()
                fun main() {
                    println("main 1")
                    setup()
                    both()
                    run { click() }
                    run(::handed)
                    while (Store.count > 5) looped()
                }
                fun MainViewController(): platform.UIKit.UIViewController {
                    println("frame 1")
                    return platform.UIKit.UIViewController()
                }
                object Registry { init { println("object 1"); register() } }
                fun register() = println("register 1")
                class Shop { companion object { init { println("companion 1") } } }
                var title by mutableStateOf("title 1")
                var list = listOf("list 1")
                var variable = "variable 1"
                val constant = "constant 1"
                class Model : androidx.lifecycle.ViewModel() {
                    val field = "field 1"
                    init { println("block 1") }
                    fun method() = "method 1"
                }
                class Holder(val text: String) { var taps = 0 }
                fun held() = "held 1"
                fun text() = "text 1"
                @Composable fun Screen() { Text("screen 1") }
                @Composable fun App() {
                    val holder = remember { Holder(held()) }
                    val model = remember { Model() }
                    both()
                    SideEffect { tap = { navigation.navigate("tapped 1"); open() } }
                    Text(title + list + variable + constant + holder.text + model.method() + text())
                    androidx.navigation.NavHost("home") {
                        composable(route = "details") { Screen() }
                        composable(route = "settings") { Screen() }
                    }
                }
                """
                ) +
                """
                |
                |// FILE: ViewModel.kt
                |package androidx.lifecycle
                |abstract class ViewModel
                |// FILE: UIKit.kt
                |package platform.UIKit
                |class UIViewController
                |// FILE: Navigation.kt
                |package androidx.navigation
                |import androidx.compose.runtime.Composable
                |class NavGraphBuilder
                |@Composable fun NavHost(start: String, builder: NavGraphBuilder.() -> Unit) { NavGraphBuilder().builder() }
                |class NavController { fun navigate(route: String) {} }
                |fun NavGraphBuilder.composable(route: String, content: @Composable () -> Unit) {}
                """
                    .trimMargin()
    }
}
