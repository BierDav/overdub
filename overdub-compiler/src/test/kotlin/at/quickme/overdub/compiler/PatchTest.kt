package at.quickme.overdub.compiler

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

/**
 * Every test builds a small app in version A with the plugin, turns version B into a patch, loads
 * the patch into the compiled version A and compares it with a native build of version B.
 */
class PatchTest {
    @Test
    fun `patched app behaves like the native build of the new version`() {
        val a =
            """
            data class Item(val name: String, val price: Int)
            fun items() = listOf(Item("tea", 3), Item("cake", 5), Item("juice", 4))
            fun total(items: List<Item>): Int = items.sumOf { it.price }
            fun result(): String = items().joinToString { it.name } + " = " + total(items())
            """
        val b =
            """
            data class Item(val name: String, val price: Int, val count: Int = 2)
            sealed interface Discount { data class Percent(val value: Int) : Discount; object None : Discount }
            fun items() = listOf(Item("tea", 3), Item("cake", 5, count = 1), Item("juice", 4))
            fun discount(sum: Int): Discount = if (sum > 15) Discount.Percent(10) else Discount.None
            fun total(items: List<Item>): Int {
                val sum = items.sumOf { it.price * it.count }
                return when (val d = discount(sum)) { is Discount.Percent -> sum - sum * d.value / 100; Discount.None -> sum }
            }
            fun result(): String = items().joinToString { it.name } + " = " + total(items()) + " " + items().first()
            """
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `changed composable keeps state and recomposes`() {
        val a =
            composeApp(
                """
                @Composable fun App() { Text("count " + Store.count) }
                """
            )
        val b =
            composeApp(
                """
                @Composable fun Row(label: String) { Text("> " + label) }
                @Composable fun App() {
                    val start = remember { Store.count }
                    Text("count " + Store.count + " since " + start)
                    if (Store.count > 0) Row("more than zero")
                }
                """
            )
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `removed init block does not run any more`() {
        val a =
            """
            val log = ArrayList<String>()
            class Tracker(val name: String) { init { log.add("created " + name) } }
            fun result(): String { val t = Tracker("x"); return t.name + log }
            """
        val b =
            """
            val log = ArrayList<String>()
            class Tracker(val name: String)
            fun result(): String { val t = Tracker("x"); return t.name + log }
            """
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `everything interpreted behaves like native`() {
        val source =
            """
            enum class Level { LOW, HIGH }
            interface Shape { fun area(): Double }
            class Square(val side: Double) : Shape { override fun area() = side * side }
            fun fib(n: Int): Long = if (n < 2) n.toLong() else fib(n - 1) + fib(n - 2)
            fun level(x: Int) = if (x > 10) Level.HIGH else Level.LOW
            fun safe(block: () -> Int): String = try { "ok " + block() } catch (e: IllegalStateException) { "failed " + e.message } finally { }
            fun result(): String {
                val shapes: List<Shape> = listOf(Square(1.5), Square(2.0))
                var shifted = -17
                repeat(3) { shifted = shifted shr 1 }
                return listOf(fib(15), level(11), shapes.sumOf { it.area() }, safe { 1 }, safe { error("no") }, shifted, -17 ushr 28).toString()
            }
            """
        val app = Build(source)
        app.compile(app.host, "mode" to "force", "out" to app.patch.path)
        assertEquals(app.run(app.host, patched = false), app.run(app.host, patched = true))
    }

    @Test
    fun `patch for another app version is refused`() {
        val first = Build("fun result(): String = \"a\"")
        val second = Build("fun other() = 1\nfun result(): String = \"c\"")
        first.compileHost()
        second.compileHost()
        first.compilePatch("fun result(): String = \"b\"")
        val e =
            assertFailsWith<InvocationTargetException> {
                second.run(second.host, patched = true, patch = first.patch)
            }
        assertContains(e.targetException.message.orEmpty(), "patch is for host")
    }

    @Test
    fun `call that the installed app cannot reach refuses the patch build`() {
        val app = Build("fun result(): String = \"a\"")
        app.compileHost()
        val messages =
            app.compilePatch(
                "fun result(): String = java.util.Currency.getInstance(\"EUR\").symbol",
                expectSuccess = false,
            )
        assertContains(messages, "native API not in this app build")
        assertTrue(!app.patch.exists(), "a refused patch must not leave a file behind")
    }

    private fun assertPatchMatchesNative(a: String, b: String) {
        val app = Build(a)
        app.compileHost()
        app.compilePatch(b)
        val native =
            Build(b).run {
                compile(host)
                run(host, patched = false)
            }
        val before = app.run(app.host, patched = false)
        assertNotEquals(
            before,
            native,
            "the two versions have to differ, otherwise this test proves nothing",
        )
        assertEquals(native, app.run(app.host, patched = true))
    }

    private fun composeApp(ui: String) =
        """
        class Node { var text = "root"; val children = ArrayList<Node>(); fun dump(): String = text + children.map { it.dump() } }
        class NodeApplier(root: Node) : AbstractApplier<Node>(root) {
            override fun insertTopDown(index: Int, instance: Node) { current.children.add(index, instance) }
            override fun insertBottomUp(index: Int, instance: Node) {}
            override fun remove(index: Int, count: Int) { repeat(count) { current.children.removeAt(index) } }
            override fun move(from: Int, to: Int, count: Int) = error("not needed")
            override fun onClear() { root.children.clear() }
        }
        object Store { var count by mutableStateOf(0) }
        @Composable fun Text(value: String) { ComposeNode<Node, NodeApplier>(::Node) { set(value) { text = it } } }
        $ui
        fun result(): String = runBlocking {
            val clock = BroadcastFrameClock()
            val root = Node()
            val recomposer = Recomposer(coroutineContext + clock)
            val job = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
            val composition = Composition(NodeApplier(root), recomposer)
            composition.setContent { App() }
            var out = root.dump()
            for (frame in 1L..2L) {
                Store.count++
                Snapshot.sendApplyNotifications()
                yield()
                clock.sendFrame(frame)
                yield()
                out += " | " + root.dump()
            }
            composition.dispose()
            recomposer.cancel()
            job.join()
            out
        }
        """
}

private class Build(private val source: String) {
    private val dir = kotlin.io.path.createTempDirectory("overdub").toFile()
    private val manifest = File(dir, "manifest")
    private val surface = File(dir, "surface.txt").apply { writeText(SURFACE) }
    val host = File(dir, "host")
    val patch = File(dir, "patch.bin")

    fun compileHost() = compile(host, "mode" to "host", "manifest" to manifest.path)

    fun compilePatch(changed: String, expectSuccess: Boolean = true): String =
        compile(
            File(dir, "ignored"),
            "mode" to "patch",
            "manifest" to manifest.path,
            "out" to patch.path,
            source = changed,
            expectSuccess = expectSuccess,
        )

    /** Without [options] this is a plain Kotlin and Compose build. */
    fun compile(
        out: File,
        vararg options: Pair<String, String>,
        source: String = this.source,
        expectSuccess: Boolean = true,
    ): String {
        val sources = File(out.path + ".src").apply { mkdirs() }
        File(sources, "App.kt").writeText(HEADER + source.trimIndent())
        File(sources, "Host.kt").writeText(HOST)
        for (name in listOf("Stdlib.kt", "Compose.kt")) File(TEMPLATES, name)
            .copyTo(File(sources, name), overwrite = true)

        val args =
            mutableListOf(
                sources.path,
                "-d",
                out.path,
                "-cp",
                CLASSPATH,
                "-no-stdlib",
                "-no-reflect",
                "-nowarn",
                "-jvm-target",
                "17",
            ) +
                "-opt-in=androidx.compose.runtime.InternalComposeApi,androidx.compose.runtime.ComposeCompilerApi" +
                "-Xplugin=$COMPOSE_PLUGIN"
        val overdub =
            if (options.isEmpty()) emptyList()
            else
                listOf(
                    "-Xplugin=$PLUGIN",
                    "-Xcompiler-plugin-order=at.quickme.overdub.surface>androidx.compose.compiler.plugins.kotlin",
                    "-Xcompiler-plugin-order=androidx.compose.compiler.plugins.kotlin>at.quickme.overdub",
                ) +
                    pluginOptions(
                        "at.quickme.overdub",
                        options.toList() + ("host" to "sample.Host"),
                    ) +
                    pluginOptions(
                        "at.quickme.overdub.surface",
                        listOf("host" to "sample.Host", "surface" to surface.path),
                    )

        val messages = ByteArrayOutputStream()
        val exit = K2JVMCompiler().exec(PrintStream(messages), *(args + overdub).toTypedArray())
        assertEquals(expectSuccess, exit == ExitCode.OK, messages.toString())
        return messages.toString()
    }

    /**
     * Runs `result()` of the compiled app in a class loader of its own, with the patch installed or
     * without.
     */
    fun run(classes: File, patched: Boolean, patch: File = this.patch): String {
        val urls =
            (listOf(classes) + CLASSPATH.split(File.pathSeparator).map(::File)).map {
                it.toURI().toURL()
            }
        URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader()).use { loader ->
            if (patched) {
                val host = loader.loadClass("sample.Host").getField("INSTANCE").get(null)
                val type = loader.loadClass("at.quickme.overdub.Overdub")
                val overdub = type.getField("INSTANCE").get(null)
                val parse =
                    type.getMethod(
                        "parse",
                        ByteArray::class.java,
                        Int::class.java,
                        loader.loadClass("at.quickme.overdub.OverdubHost"),
                    )
                val module = parse.invoke(overdub, patch.readBytes(), 0, host)
                type.getMethod("install", module.javaClass).invoke(overdub, module)
            }
            return loader.loadClass("sample.AppKt").getMethod("result").invoke(null) as String
        }
    }

    private fun pluginOptions(plugin: String, options: List<Pair<String, String>>) =
        options.flatMap { (name, value) ->
            listOf("-P", "plugin:$plugin:$name=$value")
        }

    private companion object {
        /** Library API that patches may use although version A does not. */
        const val SURFACE =
            "c androidx.compose.runtime/Composer\nf androidx.compose.runtime/remember\nf kotlin.collections/first\n"
        val PLUGIN: String = System.getProperty("overdub.plugin")
        val TEMPLATES: String = System.getProperty("overdub.templates")
        val CLASSPATH: String = System.getProperty("overdub.classpath")
        val COMPOSE_PLUGIN: String =
            CLASSPATH.split(File.pathSeparator).single { "kotlin-compose-compiler-plugin" in it }
        const val HEADER =
            "package sample\nimport androidx.compose.runtime.*\nimport androidx.compose.runtime.snapshots.Snapshot\nimport kotlinx.coroutines.*\n"
        const val HOST =
            """package sample
object Host : at.quickme.overdub.OverdubHost() {
    override val hostId: String get() = ""
    override val nFns: Int get() = 0
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
}
"""
    }
}
