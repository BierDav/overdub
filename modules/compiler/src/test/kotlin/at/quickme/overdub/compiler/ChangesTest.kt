package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.SmallResources.accessor
import at.quickme.overdub.compiler.SmallResources.file
import at.quickme.overdub.compiler.SmallResources.text
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Every kind of change in a module, for every place that the module can have in an app. An update
 * may only do the same as a new store build, or it is refused. It must never do something else, and
 * never contain nothing.
 */
class ChangesTest {
    /**
     * One change. The app shows `old` for it, and `new` after the change.
     *
     * @param use what shows it in Kotlin
     * @param java the same in Java, empty if Java cannot use it
     * @param direct another way in Kotlin, past the functions of the module with the change
     */
    private class Kind(
        val name: String,
        val old: String,
        val new: String,
        val use: String,
        val java: String = "",
        val direct: String = "",
    )

    @Test
    fun `the module that starts the app uses it`() =
        check("// MODULE: app(ui, lib)\n$USE\nfun result() = show { Use() } + $APP")

    @Test
    fun `a module with the plugin is in between`() =
        check(
            "// MODULE: mid(ui, lib)\n$USE\n$MIDDLE\n" +
                "// MODULE: app(mid, lib)\nfun result() = show { Use() } + middle() + $APP"
        )

    @Test
    fun `the module in between passes it on with api`() =
        check(
            "// MODULE: mid(api ui)\n$MIDDLE\n" +
                "// MODULE: app(mid, lib)\n$USE\nfun result() = show { Use() } + middle() + $APP"
        )

    @Test
    fun `only a module without the plugin leads to it`() =
        check(
            "// PLAIN: mid(ui, lib)\n$PLAIN_USE\n" +
                "// MODULE: app(mid, lib)\nfun result() = show { PlainUse() } + $APP"
        )

    @Test
    fun `a module without the plugin uses it as well`() =
        check(
            "// PLAIN: mid(ui, lib)\n$PLAIN_USE\n" +
                "// MODULE: app(mid, ui, lib)\n$USE\nfun result() = show { Use(); PlainUse() } + $APP"
        )

    @Test
    fun `another module has the same names`() =
        check(
            "// MODULE: mid(ui, lib)\n$PLAIN_USE\n$MIDDLE\n" +
                "// MODULE: twin\n// FILE: Kinds.kt\n${kinds(emptySet(), CODE)}\n" +
                "// MODULE: other(twin, lib)\n${use("Other", CODE.filter { it.use != "" })}\n" +
                "// MODULE: app(mid, other, lib)\n" +
                "fun result() = show { PlainUse(); Other() } + middle() + $APP",
            refused = CODE.filter { it.use != "" }.joinToString { it.name } + ", module in between",
        )

    @Test
    fun `the module that starts the app has the same names`() =
        check(
            "// MODULE: mid(ui, lib)\n$PLAIN_USE\n$MIDDLE\n" +
                "// MODULE: app(mid, lib)\nfun result() = show { PlainUse() } + middle() + $APP\n" +
                "// FILE: Kinds.kt\n${kinds(emptySet(), CODE)}",
            refused = CODE.filter { it.use != "" }.joinToString { it.name } + ", module in between",
        )

    @Test
    fun `Java code of another module uses it`() =
        check(
            "// MODULE: mid(ui)\nfun mid() = Show.all()\n$MIDDLE\n$JAVA\n" +
                "// MODULE: app(mid)\nfun result() = mid() + middle() + $APP",
            JAVA_KINDS,
        )

    @Test
    fun `Java code of the same module uses it`() =
        check("// MODULE: app(ui)\nfun result() = Show.all() + $APP", JAVA_KINDS, more = JAVA)

    @Test
    fun `Java code of a module without the plugin uses it`() =
        check(
            "// PLAIN: mid(ui)\nfun mid() = Show.all()\n$JAVA\n" +
                "// MODULE: app(mid, ui)\nfun result() = mid() + $APP",
            JAVA_KINDS,
        )

    /**
     * @param users the other modules of the app
     * @param more code for the module with the changes
     * @param refused the kinds that cannot be an update there. All others have to work.
     * @param needless the same for those that would be right, but Overdub cannot be sure
     */
    private fun check(
        users: String,
        kinds: List<Kind> = KINDS,
        more: String = "",
        refused: String = "",
        needless: String = "",
    ) {
        val all = kinds + OTHERS.filter { it.old in users }
        fun version(changed: Set<Kind>) =
            "// PLAIN: lib\n$LIBRARY\n// MODULE: ui(lib)\n${ui(changed)}\n$more\n" +
                OTHERS.filter { it in changed }.fold(users) { text, it -> text.replace(it.old, it.new) }
        val stuck = (refused.split(", ") + needless.split(", ")).toSet() - ""
        assertEquals(emptySet(), stuck - all.map { it.name }.toSet())
        val store = Modules(version(emptySet()), isShared = true)
        store.compileHost()
        val before = store.run(store.host).lines()
        fun native(changes: Set<Kind>) =
            Modules(version(changes), isShared = true).run { run(compile("native")) }.lines()
        // Every kind has lines of its own, so one build shows what each of them does.
        val after = native(all.filterTo(HashSet()) { it.name !in stuck })
        fun expected(kind: Kind) =
            if (kind.name in stuck) native(setOf(kind))
            else
                before.zip(after) { a, b ->
                    if (a.removePrefix("direct ").startsWith(kind.name + ":")) b else a
                }
        fun result(kind: Kind): String {
            val app = store.copy()
            val reason =
                app.tryUpdate(version(setOf(kind))).ifEmpty {
                    app.changedLibraries().joinToString { "$it has other code" }
                }
            if (reason != "") return "refused: " + reason.lines().last { it.isNotBlank() }
            val shown = runCatching { app.run(app.host, app.update).lines() }
            val native = runCatching { expected(kind) }
            if (native.isSuccess && shown == native) return "same"
            fun other(a: Result<List<String>>, b: Result<List<String>>) =
                a.map { it - b.getOrDefault(emptyList()).toSet() }.toString()
            return "WRONG: ${other(shown, native)} instead of ${other(native, shown)}"
        }
        // In another order everywhere, so that few places need the same module at the same time.
        val order = all.shuffled(Random(users.hashCode()))
        val results = order.parallelStream().map { it to result(it) }.toList().toMap()
        val found = all.associate { it.name to results.getValue(it) }
        println(found.entries.joinToString("\n") { (name, what) -> "$name\t$what" })
        for (kind in all) if (kind.name !in stuck)
            assertNotEquals(before, expected(kind), "${kind.name} changes nothing")
        val wrong = found.filter { (name, what) ->
            if (name in stuck) !what.startsWith("refused") else what != "same"
        }
        assertEquals("", wrong.entries.joinToString("\n") { (name, what) -> "$name: $what" })
    }

    private companion object {
        val CODE =
            listOf(
                Kind(
                    "body",
                    "fun body() = \"old\"",
                    "fun body() = \"new\"",
                    "body()",
                    "KindsKt.body()",
                ),
                Kind(
                    "private function",
                    "private fun secret() = \"old\"\nfun shown() = secret()",
                    "private fun secret() = \"new\"\nfun shown() = secret()",
                    "shown()",
                    "KindsKt.shown()",
                ),
                Kind(
                    "new function",
                    "fun caller() = \"old\"",
                    "fun caller() = fresh()\nfun fresh() = \"new\"",
                    "caller()",
                    "KindsKt.caller()",
                ),
                Kind(
                    "removed function",
                    "fun last() = gone()\nfun gone() = \"old\"",
                    "fun last() = \"new\"",
                    "last()",
                    "KindsKt.last()",
                ),
                Kind(
                    "default value",
                    "@JvmOverloads fun byDefault(x: String = \"old\") = x",
                    "@JvmOverloads fun byDefault(x: String = \"new\") = x",
                    "byDefault()",
                    "KindsKt.byDefault()",
                ),
                Kind(
                    "constant",
                    "const val CONSTANT = \"old\"",
                    "const val CONSTANT = \"new\"",
                    "CONSTANT",
                    "KindsKt.CONSTANT",
                ),
                Kind(
                    "inline function",
                    "inline fun inlined(f: () -> Unit): String { f(); return \"old\" }",
                    "inline fun inlined(f: () -> Unit): String { f(); return \"new\" }",
                    "inlined {}",
                    "KindsKt.inlined(() -> kotlin.Unit.INSTANCE)",
                ),
                Kind(
                    "start value",
                    "val start = \"old\"",
                    "val start = \"new\"",
                    "start",
                    "KindsKt.getStart()",
                ),
                Kind(
                    "start value of a variable",
                    "var state = \"old\"",
                    "var state = \"new\"",
                    "state",
                    "KindsKt.getState()",
                ),
                Kind(
                    "computed start value",
                    "val computed = listOf(\"old\").first()",
                    "val computed = listOf(\"new\").first()",
                    "computed",
                    "KindsKt.getComputed()",
                ),
                Kind(
                    "getter instead of a value",
                    "val got = \"old\"",
                    "val got get() = \"new\"",
                    "got",
                    "KindsKt.getGot()",
                ),
                Kind(
                    "value in an object",
                    "object Config { val host = \"old\" }",
                    "object Config { val host = \"new\" }",
                    "Config.host",
                    "Config.INSTANCE.getHost()",
                ),
                Kind(
                    "computed value in an object",
                    "object Ports { val first = listOf(\"old\").first() }",
                    "object Ports { val first = listOf(\"new\").first() }",
                    "Ports.first",
                    "Ports.INSTANCE.getFirst()",
                ),
                Kind(
                    "variable in a companion",
                    "class Rates { companion object { var rate = \"old\" } }",
                    "class Rates { companion object { var rate = \"new\" } }",
                    "Rates.rate",
                    "Rates.Companion.getRate()",
                ),
                Kind(
                    "constant in a companion",
                    "class Limits { companion object { const val MOST = \"old\" } }",
                    "class Limits { companion object { const val MOST = \"new\" } }",
                    "Limits.MOST",
                    "Limits.MOST",
                ),
                Kind(
                    "value in a class",
                    "class Counter { val start = \"old\" }",
                    "class Counter { val start = \"new\" }",
                    "Counter().start",
                    "new Counter().getStart()",
                ),
                Kind(
                    "new field",
                    "class Screen { fun title() = \"old\" }",
                    "class Screen { val title = listOf(\"new\"); fun title() = title.first() }",
                    "Screen().title()",
                    "new Screen().title()",
                ),
                Kind(
                    "constructor parameter",
                    "class Item(val name: String) { fun show() = name }",
                    "class Item(val name: String, val more: String = \"new\") { fun show() = more }",
                    "Item(\"old\").show()",
                ),
                Kind(
                    "first constructor parameter",
                    "class Row { fun show() = \"old\" }",
                    "class Row(val name: String = \"new\") { fun show() = name }",
                    "Row().show()",
                    "new Row().show()",
                ),
                Kind(
                    "default value of a constructor",
                    "class Column(val name: String = \"old\")",
                    "class Column(val name: String = \"new\")",
                    "Column().name",
                    "new Column().getName()",
                ),
                Kind(
                    "overridden member",
                    "open class Shape { open fun name() = \"old\" }\nclass Circle : Shape()",
                    "open class Shape { open fun name() = \"old\" }\nclass Circle : Shape() { override fun name() = \"new\" }",
                    "Circle().name()",
                    "new Circle().name()",
                ),
                Kind(
                    "override that is gone",
                    "open class Animal { open fun name() = \"new\" }\nclass Dog : Animal() { override fun name() = \"old\" }",
                    "open class Animal { open fun name() = \"new\" }\nclass Dog : Animal()",
                    "Dog().name()",
                    "new Dog().name()",
                ),
                Kind(
                    "member that moves up",
                    "open class Plant\nclass Tree : Plant() { fun name() = \"old\" }",
                    "open class Plant { fun name() = \"new\" }\nclass Tree : Plant()",
                    "Tree().name()",
                    "new Tree().name()",
                ),
                Kind(
                    "super class",
                    "open class One { open fun name() = \"old\" }\nopen class Two { open fun name() = \"new\" }\nclass Both : One()",
                    "open class One { open fun name() = \"old\" }\nopen class Two { open fun name() = \"new\" }\nclass Both : Two()",
                    "Both().name()",
                    "new Both().name()",
                ),
                Kind(
                    "enum",
                    "enum class Color { OLD }",
                    "enum class Color { NEW, OLD }",
                    "Color.values()[0].name.lowercase()",
                    "Color.values()[0].name().toLowerCase()",
                ),
                Kind(
                    "parameter with an overload",
                    "@JvmOverloads fun price(a: String) = a",
                    "@JvmOverloads fun price(a: String, b: String = \"new\") = b",
                    "price(\"old\")",
                    "KindsKt.price(\"old\")",
                ),
                Kind(
                    "function instead of an overload",
                    "@JvmOverloads fun cost(a: String, b: String = \"old\") = b",
                    "fun cost(a: String) = \"new\"",
                    "cost(\"\")",
                    "KindsKt.cost(\"\")",
                ),
                Kind(
                    "function that fits better",
                    "fun pick(a: Any) = \"old\"",
                    "fun pick(a: Any) = \"old\"\nfun pick(a: String) = \"new\"",
                    "pick(\"\")",
                    "KindsKt.pick(\"\")",
                ),
                Kind(
                    "parameter that can be null",
                    "fun wide(a: String) = \"old\"",
                    "fun wide(a: String?) = \"new\"",
                    "wide(\"\")",
                    "KindsKt.wide(\"\")",
                ),
                Kind(
                    "function instead of a getter",
                    "val label get() = \"old\"",
                    "fun getLabel() = \"new\"",
                    "",
                    "KindsKt.getLabel()",
                ),
                Kind(
                    "other function with the name for Java",
                    "@JvmName(\"tag\") fun one() = \"old\"",
                    "@JvmName(\"tag\") fun two() = \"new\"",
                    "",
                    "KindsKt.tag()",
                ),
                Kind(
                    "composable",
                    "@Composable fun composed() = remember { \"old\" }",
                    "@Composable fun composed() = remember { listOf(\"new\").first() }",
                    "composed()",
                ),
                // Compose moves a lambda that captures nothing into an object of the file.
                Kind(
                    "content",
                    "@Composable fun card() = Box { it.append(\"old\") }",
                    "@Composable fun card() = Box { it.append(\"new\") }",
                    "card()",
                ),
                Kind(
                    "content in a value",
                    "val content = @Composable { s: StringBuilder -> s.append(\"old\"); Unit }",
                    "val content = @Composable { s: StringBuilder -> s.append(\"new\"); Unit }",
                    "Box(content)",
                ),
            )

        val FILES =
            listOf(
                Kind(
                    "text",
                    "@Composable fun title() = stringResource(Res.string.title)\n" +
                        text("title", "old"),
                    "@Composable fun title() = stringResource(Res.string.title)\n" +
                        text("title", "new"),
                    "title()",
                    direct = "stringResource(Res.string.title)",
                ),
                Kind(
                    "image",
                    "@Composable fun logo() = (painterResource(Res.drawable.logo) as Picture).text\n" +
                        accessor("drawable", "logo", "old"),
                    "@Composable fun logo() = (painterResource(Res.drawable.logo) as Picture).text\n" +
                        accessor("drawable", "logo", "new"),
                    "logo()",
                    direct = "(painterResource(Res.drawable.logo) as Picture).text",
                ),
                Kind(
                    "font",
                    "@Composable fun font() = $FONT\n" + accessor("font", "block", "old"),
                    "@Composable fun font() = $FONT\n" + accessor("font", "block", "new"),
                    "font()",
                    direct = FONT,
                ),
                Kind(
                    "file",
                    "fun data() = read(\"files/data.txt\")" + file("files/data.txt", "old"),
                    "fun data() = read(\"files/data.txt\")" + file("files/data.txt", "new"),
                    "data()",
                    direct = "read(\"files/data.txt\")",
                ),
                Kind(
                    "removed file",
                    "fun less() = read(\"files/less.txt\")" + file("files/less.txt", "old"),
                    "fun less() = read(\"files/less.txt\")",
                    "less()",
                ),
                Kind(
                    "new file",
                    "fun more() = read(\"files/more.txt\")",
                    "fun more() = read(\"files/more.txt\")" + file("files/more.txt", "new"),
                    "more()",
                ),
            )

        const val FONT =
            "(Font(Res.font.block) as androidx.compose.ui.text.font.TextFont).text.substringAfterLast(' ')"

        /** Changes in the modules that use the one with all the others, to see that it still works. */
        val OTHERS =
            listOf(
                Kind(
                    "module in between",
                    "fun middle() = \"\\nmodule in between: old\" + fixed()",
                    "fun middle() = \"\\nmodule in between: new\" + fixed()",
                    "",
                ),
                Kind(
                    "module that starts the app",
                    "\"\\nmodule that starts the app: old\"",
                    "\"\\nmodule that starts the app: new\"",
                    "",
                ),
            )
        /** What never changes in the module with all the others. */
        const val FIXED =
            "fun fixed() = \"\"\n" +
                "@Composable fun Box(content: @Composable (StringBuilder) -> Unit): String { val s = StringBuilder(); content(s); return s.toString() }"
        val MIDDLE = OTHERS[0].old
        val APP = OTHERS[1].old

        val KINDS = (CODE + FILES).filter { it.use != "" }
        val JAVA_KINDS = CODE.filter { it.java != "" }

        val PLAIN_USE = use("PlainUse", KINDS)
        val USE = use("Use", KINDS)

        fun use(name: String, all: List<Kind>) =
            all.joinToString("\n", "$IMPORTS\n@Composable fun $name() {\n", "\n}") {
                "Text(\"${it.name}: \" + ${it.use})" +
                    if (it.direct == "") "" else "\nText(\"direct ${it.name}: \" + ${it.direct})"
            }

        val JAVA =
            JAVA_KINDS.joinToString(
                "",
                "// FILE: sample/Show.java\npackage sample;\npublic class Show {\n" +
                    "public static String all() {\nreturn \"\"",
                ";\n}\n}",
            ) {
                "\n+ \"${it.name}: \" + ${it.java} + \"\\n\""
            }

        const val IMPORTS = "import org.jetbrains.compose.resources.*"

        fun kinds(changed: Set<Kind>, all: List<Kind>) =
            all.joinToString("\n", "$FIXED\n") { if (it in changed) it.new else it.old }

        fun ui(changed: Set<Kind>) =
            "// FILE: Kinds.kt\n${kinds(changed, CODE)}\n" +
                FILES.withIndex().joinToString("\n") { (i, it) ->
                    "// FILE: File$i.kt\n$IMPORTS\n" + if (it in changed) it.new else it.old
                } +
                "\n// FILE: Res.kt\n${SmallResources.RES}\n" +
                "fun read(path: String) = try { runBlocking { Res.readBytes(path) }.decodeToString().trim() } catch (e: MissingResourceException) { \"nothing\" }"

        val LIBRARY =
            composeApp("").substringBefore("object Store").trimIndent() +
                """

                @Composable fun Text(value: String) { ComposeNode<Node, NodeApplier>(::Node) { set(value) { text = it } } }
                fun show(content: @Composable () -> Unit): String = runBlocking {
                    val root = Node()
                    val recomposer = Recomposer(coroutineContext)
                    val composition = Composition(NodeApplier(root), recomposer)
                    composition.setContent(content)
                    val all = root.children.joinToString("\n") { it.text }
                    composition.dispose()
                    recomposer.cancel()
                    all
                }
                """
                    .trimIndent() +
                SmallResources.filesOf()
    }
}
