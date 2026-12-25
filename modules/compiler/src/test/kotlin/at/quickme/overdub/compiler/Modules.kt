package at.quickme.overdub.compiler

import java.io.File
import java.net.URLClassLoader
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Updates version [a] of an app with several modules to [b] and compares with a native build of
 * [b].
 *
 * @return the report about the update
 */
internal fun assertUpdateMatchesNative(a: String, b: String): String {
    val app = Modules(a)
    app.compileHost()
    val before = app.run(app.host)
    val native = Modules(b).run { run(compile("native")) }
    assertNotEquals(before, native, "without a difference this test proves nothing")
    val report = app.compileUpdate(b)
    assertEquals(native, app.run(app.host, app.update))
    return report
}

/** What the update of [a] to [b] is refused with. */
internal fun refusal(a: String, b: String): String {
    val app = Modules(a)
    app.compileHost()
    return app.compileUpdate(b, expectSuccess = false)
}

/**
 * An app with several modules, which are compiled one after the other like Gradle does it.
 *
 * `// MODULE: name(other, …)` starts a module that uses others, `// PLAIN: …` one without the
 * plugin. The last one starts the app and has a function `result()`. Everything is in the package
 * `sample`. `// FILE: folder/Name.kt` starts another file of a module.
 *
 * A module only sees what it uses itself, like with `implementation` in Gradle. Those who use a
 * module with `(api other)` see the other one as well.
 *
 * Files in `composeResources` are those of the module that has them, see [SmallResources].
 */
internal class Modules(source: String) {
    private val dir =
        kotlin.io.path.createTempDirectory("overdub-modules").toFile().also {
            Runtime.getRuntime().addShutdownHook(Thread { it.deleteRecursively() })
        }
    private val modules = parse(source)
    val host
        get() = File(dir, "host")

    val update = File(dir, "update.ovd")
    private val report = File(dir, "report.txt")

    /** Manifests of modules without any code. */
    private val more = ArrayList<String>()

    class Source(
        val name: String,
        val uses: List<String>,
        val api: Set<String>,
        val hasPlugin: Boolean,
        val code: String,
    ) {
        val isApp = name == "app"
        val file = name.replaceFirstChar(Char::uppercase)

        /** Like the Gradle plugin: only with the library of Compose there are functions for it. */
        val showsFiles = "import org.jetbrains.compose.resources" in code && NO_WRAPPERS !in code
        val hostName = "sample." + if (isApp) "Host" else "${file}Host"
    }

    private fun parse(source: String): List<Source> =
        source.split(Regex("(?m)^ *// (?=MODULE: |PLAIN: )")).drop(1).map { text ->
            val (kind, name, uses) =
                checkNotNull(HEAD.matchAt(text, 0)) { "no module: $text" }.destructured
            val all = uses.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val names = all.map { it.removePrefix("api ") }
            val api = names.filterTo(HashSet()) { "api $it" in all }
            Source(name, names, api, kind == "MODULE", text.substringAfter('\n'))
        }

    /** All modules behind [m], the ones that it needs itself first. */
    private fun behind(m: Source, all: List<Source>): List<Source> {
        val direct = m.uses.map { name -> all.single { it.name == name } }
        return (direct + direct.flatMap { behind(it, all) }).distinct()
    }

    /** What the compiler sees of the others when it compiles [m]. */
    private fun visible(
        m: Source,
        all: List<Source>,
        names: Collection<String> = m.uses,
    ): List<Source> {
        val direct = names.map { name -> all.single { it.name == name } }
        return (direct + direct.flatMap { visible(it, all, it.api) }).distinct()
    }

    fun compileHost(): File =
        compile("host") { m -> listOf("mode" to "host", "manifest" to manifest(m)) }

    /** What the store build says if `core` uses [others] as well. They are there only by name. */
    fun compileHostWith(others: List<String>): String {
        var messages = ""
        for (name in others) File(dir, "$name.manifest").let {
            it.writeText("H\t$name\n@\t$name\tsample.$name.Host\n")
            more += it.path
        }
        compile("host", failed = { messages = it }) { m ->
            if (m.isApp)
                File(dir, "core.manifest").appendText(others.joinToString("") { "m\t$it\t$it\n" })
            listOf("mode" to "host", "manifest" to manifest(m))
        }
        return messages
    }

    fun compileUpdate(
        changed: String,
        expectSuccess: Boolean = true,
        mode: String = "patch",
    ): String {
        var messages = ""
        val out =
            compile(
                mode,
                parse(changed),
                { messages = it.takeUnless { expectSuccess } ?: fail(it) },
            ) { m ->
                listOf(
                    "mode" to mode,
                    "manifest" to manifest(m),
                    "out" to if (m.isApp) update.path else part(mode, m),
                    "report" to if (m.isApp) report.path else part(mode, m) + ".txt",
                )
            }
        check(out.exists())
        assertEquals(expectSuccess, messages.isEmpty(), "the update should have been refused")
        return messages.ifEmpty { report.readText() }
    }

    private fun fail(messages: String): Nothing = throw AssertionError(messages)

    private fun manifest(m: Source) = File(dir, "${m.name}.manifest").path

    fun manifests() =
        modules.filter { it.hasPlugin }.associate { it.name to File(manifest(it)).readText() }

    private fun part(mode: String, m: Source) = File(dir, "$mode/${m.name}.part").path

    /**
     * Without [options] these are plain Kotlin and Compose builds.
     *
     * @return the directory with the classes of all modules, each in its own
     */
    fun compile(
        mode: String,
        modules: List<Source> = this.modules,
        failed: (String) -> Unit = ::fail,
        options: ((Source) -> List<Pair<String, String>>)? = null,
    ): File {
        val root = File(dir, mode)
        for (m in modules) {
            val behind = behind(m, modules)
            val sources = File(root, "${m.name}.src").apply { mkdirs() }
            val files = m.code.split(Regex("(?m)^ *// FILE: "))
            File(sources, "${m.file}.kt").writeText(Build.HEADER + files.first())
            for (file in files.drop(1)) {
                if (file.startsWith("composeResources/")) {
                    writeResource(m, file, listOf(File(root, "${m.name}.resources")), root)
                    continue
                }
                val header = if ("\npackage " in file) emptyList() else listOf(Build.HEADER)
                val (first, code) =
                    file.lines().drop(1).partition { it.trimStart().startsWith("@file:") }
                File(sources, file.substringBefore('\n'))
                    .also { it.parentFile.mkdirs() }
                    .writeText((first + header + code).joinToString("\n"))
            }
            var arguments = emptyList<String>()
            if (m.hasPlugin) {
                generate(m, sources)
                if (options != null)
                    arguments = arguments(m, behind, modules, mode, options(m), root)
            }
            val (success, messages) =
                Compiler.compile(
                    sources,
                    File(root, m.name),
                    // on the JVM it is a part of the names of internal members
                    arguments + listOf("-module-name", m.name),
                    visible(m, modules).map { File(root, it.name) },
                )
            if (!success) {
                failed(messages)
                return root
            }
        }
        return root
    }

    /** Where Compose puts it for the compiler and in the app. */
    private fun writeResource(m: Source, file: String, prepared: List<File>, root: File) {
        val path = file.substringBefore('\n').trim().removePrefix("composeResources/")
        val inApp = checkNotNull(PLACE.find(m.code)) { "no Res in ${m.name}" }.groupValues[1]
        for (f in prepared + File(root, "${m.name}/composeResources/$inApp")) File(f, path)
            .also { it.parentFile.mkdirs() }
            .writeText(file.substringAfter('\n').trimEnd())
    }

    private fun arguments(
        m: Source,
        behind: List<Source>,
        all: List<Source>,
        mode: String,
        options: List<Pair<String, String>>,
        root: File,
    ): List<String> {
        val list = File(root, "${m.name}.modules")
        list.writeText(
            behind
                .filter { it.hasPlugin }
                .joinToString("") { x ->
                    val users = behind.filter { !it.hasPlugin && x in behind(it, all) }
                    val file = if (mode == "host") manifest(x) else part(mode, x)
                    file + "\t" + users.joinToString(",") { it.name } + "\n"
                } + if (m.isApp) more.joinToString("") { "$it\n" } else ""
        )
        val host = listOf("host" to m.hostName, "modules" to list.path)
        val resources = "resources" to File(root, "${m.name}.resources").path
        return Compiler.overdubArguments(
            options + resources + host + if (m.isApp) emptyList() else listOf("part" to m.name),
            host + ("defaults" to "off") + if (m.isApp) API.map { "api" to it } else emptyList(),
        )
    }

    private fun generate(m: Source, sources: File) {
        File(sources, "Host.kt")
            .writeText(
                HOST.replace("object Host", "object " + m.hostName.substringAfter('.'))
                    .replace(
                        "\n}\n",
                        if (m.showsFiles) TEXTS.replace(TEMPLATES, "$TEMPLATES.${m.name}")
                        else "\n}\n",
                    )
            )
        val more = if (m.showsFiles) listOf("Resources.kt", "ResourceFiles.kt") else emptyList()
        for (name in listOf("Stdlib.kt", "Coroutines.kt", "Compose.kt") + more) File(sources, name)
            .writeText(
                File(Compiler.TEMPLATES, name)
                    .readText()
                    .replace("package $TEMPLATES", "package $TEMPLATES.${m.name}")
            )
    }

    /** Runs `result()` in a class loader of its own, with an [update] installed or without. */
    fun run(classes: File, update: File? = null): String =
        loader(classes).use { loader ->
            if (update != null) Compiler.install(loader, update.readBytes(), "sample.Host")
            loader.loadClass("sample.AppKt").getMethod("result").invoke(null) as String
        }

    /** @param classes the directory with the classes of all modules */
    fun loader(classes: File): URLClassLoader {
        val all = modules.map { File(classes, it.name) }
        return Compiler.classLoader(all.last(), all.dropLast(1) + Compiler.LIBRARIES)
    }

    companion object {
        /** Only the app offers it. The updates of the other modules use it as well. */
        private val API =
            Build.API +
                listOf("kotlin/lazy", "kotlin/Lazy", "kotlin/String", "kotlinx.coroutines/yield") +
                listOf("listOf", "joinToString", "plus", "take").map { "kotlin.collections/$it" }

        private val HEAD = Regex("""(MODULE|PLAIN): (\w+)(?:\((.*)\))?""")

        /** In a module that does not ask updates for files, although it shows some. */
        const val NO_WRAPPERS = "// no wrappers"

        private val PLACE = Regex("\"composeResources/([^/\"]+)/")

        private val TEXTS =
            Build.TEXTS.replace(
                "\n    override",
                "\n    override val takesTexts: Boolean get() = true\n    override",
            )

        const val HOST =
            """package sample
import at.quickme.overdub.OverdubHost
object Host : OverdubHost() {
    override val hostId: String get() = ""
    override val nFns: Int get() = 0
    override val part: String get() = ""
    override val uses: List<OverdubHost> get() = emptyList()
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
}
"""
    }
}
