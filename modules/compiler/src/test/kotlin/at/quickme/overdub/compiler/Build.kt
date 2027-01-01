package at.quickme.overdub.compiler

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Updates version [a] to [b] and compares with a native build of [b].
 *
 * @return the report about the patch
 */
internal fun assertPatchMatchesNative(
    a: String,
    b: String,
    api: List<String>? = Build.API,
): String {
    val app = Build(a, api)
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
    private val api: List<String>? = API,
    absent: List<String> = emptyList(),
    private val arguments: (List<String>) -> List<String> = { it },
    private val otherPlugin: Boolean = Compiler.hasOtherPlugin,
) {
    private val dir =
        kotlin.io.path.createTempDirectory("overdub").toFile().also {
            Runtime.getRuntime().addShutdownHook(Thread { it.deleteRecursively() })
        }
    val manifest = File(dir, "manifest")
    val host = File(dir, "host")
    val patch = File(dir, "patch.bin")
    private val report = File(dir, "report.txt")

    private val absent =
        File(dir, "absent.txt").apply { writeText(absent.joinToString("") { it + "\n" }) }

    fun manifestLines(): List<String> = manifest.readLines()

    /** As if the store build were from a version that could not save entries of enums yet. */
    fun forgetSavedEntries() =
        manifest.writeText(manifestLines().filter { it != "T\tsavedEntries" }.joinToString("\n"))

    /** Of what the two plugins say about the new source. */
    val described = File(dir, "described")
    private var describedSource: Any? = null

    fun compileHost(vararg options: Pair<String, String>) =
        describe(host, manifest, source, otherPlugin, options)

    /** A store build of [source], for its [manifest]. */
    private fun describe(
        out: File,
        manifest: File,
        source: String,
        otherPlugin: Boolean,
        options: Array<out Pair<String, String>>,
        onlyManifest: Boolean = false,
    ) =
        compile(
            out,
            "mode" to "host",
            "manifest" to manifest.path,
            "absent" to absent.path,
            *options,
            source = source,
            plugin = if (otherPlugin) Compiler.OTHER_PLUGIN else null,
            onlyManifest = onlyManifest,
        )

    /** What `overdub update` does if another version of the plugin has made the store build. */
    private fun describe(changed: String, options: Array<Pair<String, String>>) {
        val source = changed to options.toList()
        if (source == describedSource) return
        describedSource = null
        described.mkdirs()
        val ignored = File(dir, "ignored")
        describe(ignored, File(described, "release.manifest"), changed, true, options)
        describe(ignored, File(described, "this.manifest"), changed, false, options, true)
        val versions =
            listOf("release", "this").map { name ->
                File(described, "$name.manifest").readLines().first { it.startsWith("V\t") }
            }
        check(versions.distinct().size == 2) { "both are the same plugin: $versions" }
        describedSource = source
    }

    fun compilePatch(
        changed: String,
        expectSuccess: Boolean = true,
        mode: String = "patch",
        full: Boolean = false,
        options: Array<Pair<String, String>> = emptyArray(),
    ): String {
        if (otherPlugin)
            try {
                describe(changed, options)
            } catch (e: AssertionError) {
                // code that does not compile
                if (expectSuccess) throw e else return e.message.orEmpty()
            }
        return compile(
            File(dir, "ignored"),
            *options,
            "described" to described.path,
            "mode" to mode,
            "full" to if (full) "1" else "0",
            "manifest" to manifest.path,
            "out" to patch.path,
            "report" to report.path,
            *(if (mode == "dev") arrayOf("refreshed" to File(dir, "refreshed").path)
            else emptyArray()),
            source = changed,
            expectSuccess = expectSuccess,
        ) + if (expectSuccess) report.readText() else ""
    }

    /** Without [options] this is a plain Kotlin and Compose build. */
    fun compile(
        out: File,
        vararg options: Pair<String, String>,
        source: String = this.source,
        expectSuccess: Boolean = true,
        plugin: String? = null,
        libraries: List<File> = Compiler.LIBRARIES,
        onlyManifest: Boolean = false,
    ): String {
        val sources = File(out.path + ".src").apply { mkdirs() }
        val prepared = File(out.path + ".resources").apply { deleteRecursively() }
        // "// FILE: <path>" starts another file
        for ((i, part) in source.trimIndent().split("// FILE: ").withIndex()) {
            val name = if (i == 0) "App.kt" else part.substringBefore('\n').trim()
            val code = if (i == 0) part else part.substringAfter('\n')
            if (name.startsWith("composeResources/")) {
                // where Compose puts it for the compiler and in the app
                val path = name.removePrefix("composeResources/")
                File(prepared, path).write(code)
                File(out, "composeResources/sample/$path").write(code)
                continue
            }
            val file = File(sources, name)
            file.parentFile.mkdirs()
            file.writeText(if (code.startsWith("package ")) code else HEADER + code)
        }
        val takesTexts = ".cvr\n" in source
        val hostCode = if (options.any { it.first == "part" }) Modules.HOST else HOST
        File(sources, "Host.kt")
            .writeText(if (takesTexts) hostCode.replace("\n}\n", TEXTS) else hostCode)
        val templates =
            listOfNotNull(
                "Stdlib.kt",
                "Coroutines.kt",
                "Compose.kt",
                "Resources.kt".takeIf { takesTexts },
                "ResourceFiles.kt".takeIf { "fun painterResource(" in source },
            )
        for (name in templates) File(Compiler.TEMPLATES, name)
            .copyTo(File(sources, name), overwrite = true)

        val overdub =
            if (options.isEmpty()) emptyList()
            else
                Compiler.overdubArguments(
                    options.toList() + ("host" to "sample.Host") + ("resources" to prepared.path),
                    listOf("host" to "sample.Host") +
                        (api?.map { "api" to it }?.plus("defaults" to "off").orEmpty()),
                    plugin ?: Compiler.PLUGIN,
                )
        val all = arguments(overdub) + if (onlyManifest) OnlyManifest.ARGUMENTS else emptyList()
        val (success, messages) = Compiler.compile(sources, out, all, libraries = libraries)
        assertEquals(expectSuccess, success, messages)
        return messages
    }

    /**
     * Runs `result()` of the compiled app in a class loader of its own, with the patch installed or
     * without.
     */
    fun run(classes: File, patched: Boolean, patch: File = this.patch): String =
        Compiler.classLoader(classes).use { loader ->
            if (patched) Compiler.install(loader, patch.readBytes(), "sample.Host")
            result(loader)
        }

    /** Installs the patch into the app after it has already run `result()`. */
    fun runBeforeAndAfter(): String =
        Compiler.classLoader(host).use { loader ->
            result(loader)
            Compiler.install(loader, patch.readBytes(), "sample.Host")
            result(loader)
        }

    private fun result(loader: ClassLoader) =
        loader.loadClass("sample.AppKt").getMethod("result").invoke(null) as String

    private fun File.write(text: String) {
        parentFile.mkdirs()
        writeText(text)
    }

    companion object {
        /** Library API that updates may use although version A does not. A short list is fast. */
        val API =
            listOf(
                "androidx.compose.runtime/Composer",
                "androidx.compose.runtime/remember",
                "kotlin.collections/first",
            )

        /** What a store build offers without any settings. */
        val DEFAULTS: List<String>? = null

        const val HEADER =
            "package sample\nimport androidx.compose.runtime.*\nimport androidx.compose.runtime.snapshots.Snapshot\nimport kotlinx.coroutines.*\nimport kotlinx.coroutines.channels.consumeEach\n"
        const val TEXTS =
            """
    override fun text(path: String, offset: Long, size: Long, record: ByteArray) =
        at.quickme.overdub.templates.keepText(path, offset, size, record)
}
"""
        const val HOST =
            """@file:OptIn(at.quickme.overdub.OverdubCompilerApi::class)
package sample
object Host : at.quickme.overdub.OverdubHost() {
    override val hostId: String get() = ""
    override val inventory: String get() = ""
    override val nFns: Int get() = 0
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
}
"""
    }
}
