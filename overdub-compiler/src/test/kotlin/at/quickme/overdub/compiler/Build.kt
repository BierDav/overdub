package at.quickme.overdub.compiler

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

/**
 * Updates version [a] to [b] and compares with a native build of [b].
 *
 * @return the report about the patch
 */
internal fun assertPatchMatchesNative(
    a: String,
    b: String,
    surface: String = Build.SURFACE,
): String {
    val app = Build(a, surface)
    app.compileHost()
    val report = app.compilePatch(b)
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
    return report
}

/**
 * A Compose app that shows [ui], the function `App`, as text: at the start and after two changes.
 */
internal fun composeApp(ui: String) =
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

/** A small app that is compiled and run in several versions. */
internal class Build(
    private val source: String,
    surface: String = SURFACE,
    absent: List<String> = emptyList(),
) {
    private val dir =
        kotlin.io.path.createTempDirectory("overdub").toFile().also {
            Runtime.getRuntime().addShutdownHook(Thread { it.deleteRecursively() })
        }
    private val manifest = File(dir, "manifest")
    private val surface = File(dir, "surface.txt").apply { writeText(surface) }
    val host = File(dir, "host")
    val patch = File(dir, "patch.bin")
    private val report = File(dir, "report.txt")

    private val absent =
        File(dir, "absent.txt").apply { writeText(absent.joinToString("") { it + "\n" }) }

    fun compileHost() =
        compile(host, "mode" to "host", "manifest" to manifest.path, "absent" to absent.path)

    fun compilePatch(changed: String, expectSuccess: Boolean = true): String =
        compile(
            File(dir, "ignored"),
            "mode" to "patch",
            "manifest" to manifest.path,
            "out" to patch.path,
            "report" to report.path,
            "resources" to File(dir, "ignored.resources").path,
            source = changed,
            expectSuccess = expectSuccess,
        ) + if (expectSuccess) report.readText() else ""

    /** Without [options] this is a plain Kotlin and Compose build. */
    fun compile(
        out: File,
        vararg options: Pair<String, String>,
        source: String = this.source,
        expectSuccess: Boolean = true,
    ): String {
        val sources = File(out.path + ".src").apply { mkdirs() }
        // "// FILE: <path>" starts another file
        for ((i, part) in source.trimIndent().split("// FILE: ").withIndex()) {
            val name = if (i == 0) "App.kt" else part.substringBefore('\n').trim()
            val code = if (i == 0) part else part.substringAfter('\n')
            if (name.endsWith(".cvr")) {
                // where Compose puts it for the compiler and in the app
                File(out.path + ".resources", "commonMain/composeResources/values/$name")
                    .write(code)
                File(out, "composeResources/sample/values/$name").write(code)
                File(TEMPLATES, "Resources.kt").copyTo(File(sources, "Resources.kt"), true)
                continue
            }
            val file = File(sources, name)
            file.parentFile.mkdirs()
            file.writeText(if (code.startsWith("package ")) code else HEADER + code)
        }
        val takesTexts = ".cvr\n" in source
        File(sources, "Host.kt").writeText(if (takesTexts) HOST.replace("\n}\n", TEXTS) else HOST)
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

    private fun File.write(text: String) {
        parentFile.mkdirs()
        writeText(text)
    }

    private fun pluginOptions(plugin: String, options: List<Pair<String, String>>) =
        options.flatMap { (name, value) ->
            listOf("-P", "plugin:$plugin:$name=$value")
        }

    companion object {
        /** Library API that patches may use although version A does not. */
        const val SURFACE =
            "c androidx.compose.runtime/Composer\nf androidx.compose.runtime/remember\nf kotlin.collections/first\n"

        /** The part of the default list that is about the standard library. */
        val STDLIB: String by lazy { surface("kotlin") }

        /** The part of the default list that is about these packages and the ones inside. */
        fun surface(vararg packages: String): String =
            SURFACE +
                File(System.getProperty("overdub.surface"))
                    .readLines()
                    .filter { l -> packages.any { l.matches(Regex("..\\Q$it\\E[./].*")) } }
                    .joinToString("\n")

        val PLUGIN: String = System.getProperty("overdub.plugin")
        val TEMPLATES: String = System.getProperty("overdub.templates")
        val CLASSPATH: String = System.getProperty("overdub.classpath")
        val COMPOSE_PLUGIN: String =
            CLASSPATH.split(File.pathSeparator).single { "kotlin-compose-compiler-plugin" in it }
        const val HEADER =
            "package sample\nimport androidx.compose.runtime.*\nimport androidx.compose.runtime.snapshots.Snapshot\nimport kotlinx.coroutines.*\nimport kotlinx.coroutines.channels.consumeEach\n"
        const val TEXTS =
            """
    override fun text(path: String, offset: Long, size: Long, record: ByteArray) =
        at.quickme.overdub.templates.keepText(path, offset, size, record)
}
"""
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
