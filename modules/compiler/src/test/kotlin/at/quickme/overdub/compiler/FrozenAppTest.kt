package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.codegen.OVERDUB_SAVED
import java.io.File
import java.lang.reflect.Modifier
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Apps with everything that they were built with, as they are in the store: their classes, their
 * manifest and the runtime of that day. They were made with beta.10. Every later version of Overdub
 * with the same format has to make an update for them, see ADR 0024. Nothing else notices if an
 * entry point suddenly expects its arguments somewhere else, or if the plugin needs a function that
 * this runtime does not have.
 *
 * If this fails, the change breaks every app that is in the store. Do without it, or raise
 * `Op.FORMAT`. Only then, or for a new version of Kotlin, delete the files and make them again:
 * `./gradlew :overdub-compiler:test --tests '*FrozenAppTest*' -Poverdub.freeze=true`. This takes
 * the version in the build script, which has to be one that is out. To test more kinds of code, add
 * another app and leave those that are there: they have the older runtime.
 */
class FrozenAppTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-frozen").toFile()
    private val classes = File(dir, "classes")
    private val runtime = File(dir, "runtime.jar")
    private val manifest = File(dir, "manifest")
    private val described = File(dir, "described").apply { mkdirs() }
    private val absent = File(dir, "absent").apply { writeText("") }

    private class App(name: String, val old: String, val new: String) {
        val file = File(System.getProperty("overdub.frozen"), "$name.zip")

        constructor(
            name: String,
            source: (Boolean) -> String,
        ) : this(name, source(false), source(true))
    }

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    @Test fun `functions and classes`() = check(App("app", ::app))

    @Test fun `a screen`() = check(App("screen", ::screen))

    /** The update build compiles the source as if it built that app. */
    @Test
    fun `the plugin needs nothing that the runtime of an app does not have`() {
        val app = App("app", ::app)
        val names =
            JarFile(Compiler.PLUGIN).use { jar ->
                jar.entries()
                    .asSequence()
                    .filter { it.name.endsWith(".class") }
                    .map { jar.getInputStream(it).readBytes().toString(Charsets.ISO_8859_1) }
                    .toList()
            }
        // As a text in a class file, it has its length in front.
        fun isInPlugin(name: String) = names.any {
            "${0.toChar()}${name.length.toChar()}$name" in it
        }
        // "overdubCheck$suffix" has the character 1 in the place of the suffix.
        val templates =
            names
                .flatMap { Regex("\u0000([\\s\\S])(overdub[A-Za-z]+\u0001[A-Za-z]*)").findAll(it) }
                .filter { it.groupValues[1].single().code == it.groupValues[2].length }
                .map { Regex(it.groupValues[2].replace(1.toChar().toString(), "[A-Za-z]*")) }
        unpack(app)
        val now = functions(Compiler.LIBRARIES.single(::isRuntime))
        val needed = now.filter { f ->
            val name = f.substringBefore('(')
            isInPlugin(name) || templates.any { it.matches(name) }
        }
        for (name in listOf("overdubBridgeS", "overdubCheckIn", "overdubCallInS")) assertContains(
            needed.map { it.substringBefore('(') },
            name,
        )
        val missing = (needed.toSet() - functions(runtime)).map { it.substringBefore('(') }
        // The plugin looks whether this one is there.
        assertEquals(listOf(OVERDUB_SAVED), missing)
    }

    /** The runtime of beta.10 cannot save an entry of an enum, and the plugin asks it for that. */
    @Test
    fun `an enum with an interface`() {
        unpack(App("app", ::app))
        val source =
            "interface Named { val title: String }\nenum class Mode(override val title: String) : Named { A(\"a\") }\nfun result() = Mode.A.title"
        describe(source, File(described, "enum.manifest"), File(dir, "ignored"), Compiler.PLUGIN)
        // what it could not make, such as the class for an entry
        val failed = File(described, "enum.manifest").readLines().filter { it.startsWith("Y\t") }
        assertEquals(emptyList(), failed)
    }

    /** The top-level functions of a runtime, with the types of their parameters. */
    private fun functions(runtime: File): Set<String> {
        val names =
            if (runtime.isDirectory)
                runtime.walk().map { it.relativeTo(runtime).invariantSeparatorsPath }.toList()
            else ZipFile(runtime).use { zip -> zip.entries().toList().map { it.name } }
        return Compiler.classLoader(runtime, Compiler.LIBRARIES.filterNot(::isRuntime)).use { loader
            ->
            names
                .filter { it.startsWith("at/quickme/overdub/") && it.endsWith("Kt.class") }
                .flatMapTo(HashSet()) { name ->
                    val c = loader.loadClass(name.removeSuffix(".class").replace('/', '.'))
                    c.declaredMethods
                        .filter { Modifier.isPublic(it.modifiers) }
                        .map { m ->
                            m.name +
                                m.parameterTypes.joinToString(",", "(", ")") { it.name } +
                                m.returnType.name
                        }
                }
        }
    }

    private fun check(app: App) {
        unpack(app)
        describe(app.new, File(described, "this.manifest"), File(dir, "ignored"), Compiler.PLUGIN)
        val update = File(dir, "update")
        val messages =
            compile(
                app.new,
                File(dir, "ignored"),
                Compiler.PLUGIN,
                "mode" to "patch",
                "manifest" to manifest.path,
                "described" to described.path,
                "out" to update.path,
            )
        assertTrue(update.exists(), "no update for an app in the store:\n$messages")
        assertEquals(native(app.new), run(update), "the app in the store does something else")
        assertEquals(native(app.old), run(null))
        assertNotEquals(run(null), run(update))
    }

    private fun native(source: String) =
        Build(source).run {
            compile(host)
            run(host, patched = false)
        }

    private fun run(update: File?): String =
        Compiler.classLoader(classes, libraries()).use { loader ->
            update?.let { Compiler.install(loader, it.readBytes(), "sample.Host") }
            loader.loadClass("sample.AppKt").getMethod("result").invoke(null) as String
        }

    /** Those of today, but with the runtime of the app. */
    private fun libraries() = Compiler.LIBRARIES.map { if (isRuntime(it)) runtime else it }

    private fun isRuntime(library: File) =
        if (library.isDirectory) File(library, OVERDUB).exists()
        else ZipFile(library).use { it.getEntry(OVERDUB) != null }

    private fun describe(source: String, manifest: File, out: File, plugin: String) {
        compile(
            source,
            out,
            plugin,
            "mode" to "host",
            "manifest" to manifest.path,
            "absent" to absent.path,
        )
    }

    private fun compile(
        source: String,
        out: File,
        plugin: String,
        vararg options: Pair<String, String>,
    ) = Build(source).compile(out, *options, plugin = plugin, libraries = libraries())

    private fun unpack(app: App) {
        // The tests run at the same time, and two of them need the same app.
        if (System.getProperty("overdub.freeze") == "true")
            synchronized(FrozenAppTest::class) { if (!app.file.exists()) freeze(app) }
        ZipFile(app.file).use { zip ->
            for (entry in zip.entries()) {
                val file = File(dir, entry.name)
                check(file.canonicalPath.startsWith(dir.canonicalPath + File.separator))
                file.parentFile.mkdirs()
                file.writeBytes(zip.getInputStream(entry).readBytes())
            }
        }
    }

    /** With the plugin and the runtime of a version that is out. */
    private fun freeze(app: App) {
        val plugin = Compiler.released("overdub-compiler")
        File(Compiler.released("overdub-runtime-jvm")).copyTo(runtime, overwrite = true)
        describe(app.old, manifest, classes, plugin)
        describe(
            app.new,
            File(described, "release.manifest"),
            File(dir, "ignored"),
            plugin,
        )
        app.file.parentFile.mkdirs()
        ZipOutputStream(app.file.outputStream().buffered()).use { zip ->
            val parts =
                classes.walk().filter { it.isFile } +
                    runtime +
                    manifest +
                    File(described, "release.manifest")
            for (file in parts.sortedBy { it.path }) {
                zip.putNextEntry(
                    ZipEntry(file.relativeTo(dir).invariantSeparatorsPath).apply { time = 0 }
                )
                zip.write(file.readBytes())
            }
        }
        dir.listFiles()
            .orEmpty()
            .filter { it != described && it != absent }
            .forEach { it.deleteRecursively() }
    }

    private companion object {
        const val OVERDUB = "at/quickme/overdub/Overdub.class"

        /** Something of each kind of code that has an entry point or a call of its own. */
        fun app(new: Boolean): String {
            fun either(a: String, b: String) = if (new) b else a
            return """
                @JvmInline value class Id(val n: Int)
                enum class Kind(val mark: String) { A("a"), B("b") }
                fun interface Listener { fun on(n: Long): String }
                interface Shape { val area: Double; fun name(short: Boolean = true) = if (short) "s" else "shape" }
                open class Base(val x: Int) { protected open fun hook(n: Int) = "base" + n; fun run() = hook(x) }
                class Child(x: Int, var y: Long) : Base(x), Shape {
                    override val area get() = x * ${either("1.5", "2.5")}
                    override fun hook(n: Int) = super.hook(n + ${either("1", "2")}) + y
                    operator fun plus(other: Child) = Child(x + other.x, y ${either("+", "*")} other.y)
                }
                data class Wide(val a: Int, val b: Long, val c: Double, val d: Float, val e: Char, val f: Boolean, val g: Byte, val h: Short, val i: String, val j: Id) {
                    val first = ${either("a", "a + b")}
                    val second = "${'$'}i${'$'}h"
                    val third = ${either("listOf(c, d)", "listOf(e, f, g)")}
                    init { count${either("++", " += 10")} }
                    val fourth = ${either("j.n", "j.n * 2")}
                    companion object { var count = 0 }
                }
                class Growing(val n: Int) { ${either("", "val more = n * 7")}
                    fun sum() = n ${either("", "+ more")} }
                object Registry { val all = LinkedHashMap<String, Any?>(); var last: String? = null; fun put(k: String, v: Any?) { all[k] = v; last = k } }
                class Names : ArrayList<String>() { override fun add(element: String) = super.add(element + "${either("1", "2")}") }
                val top = ${either("listOf(1)", "listOf(1, 2)")}
                var counter = 0
                inline fun <T> twice(f: (Int) -> T) = listOf(f(1), f(2))
                fun <T : Comparable<T>> largest(all: List<T>): T = all.max()${either("", ".also { counter++ }")}
                fun String.shout(mark: String = "!") = uppercase() + mark${either("", " + mark")}
                fun fails(n: Int): Int = if (n > ${either("1", "0")}) throw IllegalStateException("n" + n) else n
                suspend fun load(n: Int): String { delay(1); yield(); return "loaded" + ${either("n", "(n + 1)")} }
                fun kinds() = Kind.entries.joinToString { when (it) { Kind.A -> ${either("it.mark", "it.mark + it.mark")}; Kind.B -> "x" } }
                fun numbers(b: Byte, s: Short, c: Char, f: Float, u: UInt) = "" + (b + s) + c + (f ${either("+", "*")} 2) + u
                open class Loader { open suspend fun load(n: Int): String { delay(1); return "l" + n } }
                class Slow : Loader() { override suspend fun load(n: Int) = super.load(n) + "slow" }
                fun loader(): Loader = ${either("Slow()", "object : Loader() { override suspend fun load(n: Int): String { yield(); return \"new\" + n } }")}
                suspend fun use(l: Loader) = l.load(3)
                class Lock { @Synchronized fun locked() = counter ${either("+", "-")} 1 }
                class Many(val a: Int, val b: Int = 2, val c: Int = 3, val d: Int = 4, val e: Int = 5, val f: Int = 6, val g: Int = 7, val h: Int = 8, val i: Int = 9, val j: Int = 10, val k: Int = 11, val l: Int = 12) {
                    val one = a + b
                    val two = c ${either("+", "*")} d
                    val three = "" + e + f
                    val four = g ${either("+", "-")} h
                    val five = i + j + k + l
                }
                fun result(): String {
                    val r = StringBuilder()
                    r.append(runBlocking { use(loader()) }).append(Lock().locked())
                    r.append(Many(1).run { "${'$'}one ${'$'}two ${'$'}three ${'$'}four ${'$'}five" })
                    val child = Child(2, 3) + Child(4, 5)
                    r.append(child.run()).append(child.area).append(child.name())
                    r.append(Wide(1, 2, 3.0, 4f, 'e', true, 7, 8, "i", Id(10)).run { "${'$'}this ${'$'}first ${'$'}second ${'$'}third ${'$'}fourth" }).append(Wide.count)
                    r.append(Growing(3).sum())
                    Registry.put("k", Id(1)); Registry.put("l", null); r.append(Registry.all).append(Registry.last)
                    r.append(Names().apply { add("x"); add("y") }).append(top)
                    r.append(twice { counter += it; it ${either("+", "*")} 3 }).append(counter).append(largest(listOf(3, 9, 4)))
                    r.append("a".shout()).append("b".shout("?"))
                    r.append(try { fails(1) } catch (e: IllegalStateException) { e.message } finally { r.append("f") })
                    r.append(runBlocking { load(1) + coroutineScope { async { load(2) }.await() } })
                    r.append(kinds()).append(numbers(1, 2, 'c', 1.5f, 7u))
                    r.append(Listener { "on" + it ${either("", "+ counter")} }.on(5L))
                    r.append(listOf(3, 1, 2).sortedWith { a, b -> ${either("a - b", "b - a")} })
                    return r.toString()
                }
                """
        }

        fun screen(new: Boolean) =
            composeApp(
                """
                class Item(val name: String, count: Int) { var count by mutableStateOf(count) }
                val LocalMark = compositionLocalOf { "none" }
                @Composable fun Row(item: Item, mark: String = "-", more: @Composable () -> Unit) {
                    Text(item.name + mark + item.count${if (new) " + mark" else ""})
                    more()
                }
                @Composable fun Counted(add: Int = 1, onChange: (Int) -> Unit = {}) {
                    val doubled by remember { derivedStateOf { Store.count * ${if (new) "3" else "2"} } }
                    SideEffect { onChange(doubled + add) }
                    Text("" + doubled + LocalMark.current)
                }
                @Composable fun App() {
                    val item = remember { Item("a", 1) }
                    CompositionLocalProvider(LocalMark provides "${if (new) "x" else "y"}") {
                        Row(item) { Counted(onChange = { item.count = it }) }
                        for (n in 0..Store.count) key(n) { Text("n" + n${if (new) " + LocalMark.current" else ""}) }
                    }
                    ${if (new) "if (Store.count > 1) Text(\"new\")" else ""}
                }
                """
            )
    }
}
