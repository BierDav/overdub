package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.codegen.sha
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Updates version [a] of an app with several modules to [b] and compares with a native build of
 * [b].
 *
 * @return the report about the update
 */
internal fun assertUpdateMatchesNative(
    a: String,
    b: String,
    isUniversal: Boolean = false,
): String {
    val app = Modules(a, isUniversal = isUniversal)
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
 * `sample`. `// FILE: folder/Name.kt` starts another file of a module, and `// FILE: Name.java` one
 * with Java code.
 *
 * A module only sees what it uses itself, like with `implementation` in Gradle. Those who use a
 * module with `(api other)` see the other one as well. With `(only other)` a module is compiled
 * against another one that somebody else has to bring into the app, like `compileOnly`.
 *
 * Files in `composeResources` are those of the module that has them, see [SmallResources].
 *
 * @param isShared whether other apps have the same modules, so that each has to be compiled only
 *   once. That is for tests with many small apps, so what they do not need is left out, too.
 * @param isUniversal whether an update is for all builds of the app, so that it also has the
 *   functions that did not change
 */
internal class Modules(
    private val source: String,
    private val isShared: Boolean = false,
    isUniversal: Boolean = false,
) {
    private val universal =
        if (isUniversal) listOf("universal" to "embed :app/desktop") else emptyList()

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
        val only: Set<String>,
        val hasPlugin: Boolean,
        val code: String,
    ) {
        val isApp = name == "app"
        val file = name.replaceFirstChar(Char::uppercase)

        /** Like the Gradle plugin: only with the library of Compose there are functions for it. */
        val showsFiles = "import org.jetbrains.compose.resources" in code && NO_WRAPPERS !in code
        val hostName = "sample." + if (isApp) "Host" else "${file}Host"
    }

    /** The same app with its store build, for one more update at the same time. */
    fun copy() =
        Modules(source, isShared, universal.isNotEmpty()).also {
            dir.copyRecursively(it.dir, overwrite = true)
        }

    private fun parse(source: String): List<Source> =
        source.split(Regex("(?m)^ *// (?=MODULE: |PLAIN: )")).drop(1).map { text ->
            val (kind, name, uses) =
                checkNotNull(HEAD.matchAt(text, 0)) { "no module: $text" }.destructured
            val all = uses.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val names = all.map { it.removePrefix("api ").removePrefix("only ") }
            val api = names.filterTo(HashSet()) { "api $it" in all }
            val only = names.filterTo(HashSet()) { "only $it" in all }
            Source(name, names, api, only, kind == "MODULE", text.substringAfter('\n'))
        }

    /** All modules that [m] brings into the app, the ones that it needs itself first. */
    private fun behind(m: Source, all: List<Source>): List<Source> {
        val direct = (m.uses - m.only).map { name -> all.single { it.name == name } }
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
        compile("host") { m ->
            listOf("mode" to "host", "manifest" to manifest(m)) +
                if (m.isApp) universal else emptyList()
        }

    /** What `overdub update` does if another version of the plugin has made the store build. */
    private fun describe(modules: List<Source>, failed: (String) -> Unit) {
        for (mode in listOf(BY_RELEASE, BY_THIS)) compile(mode, modules, failed) { m ->
            listOf("mode" to "host", "manifest" to File(described(m), "$mode.manifest").path)
        }
    }

    private fun described(m: Source) = File(dir, "described/${m.name}").also { it.mkdirs() }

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
        val messages = tryUpdate(changed, mode)
        if (expectSuccess && messages != "") fail(messages)
        assertEquals(expectSuccess, messages.isEmpty(), "the update should have been refused")
        return messages.ifEmpty { report.readText() }
    }

    /** @return why the update to [changed] is refused, empty if it is not */
    fun tryUpdate(changed: String, mode: String = "patch"): String {
        var messages = ""
        val modules = parse(changed)
        if (Compiler.hasOtherPlugin) describe(modules) { messages = it }
        if (messages != "") return messages
        compile(mode, modules, { messages = it }) { m ->
            listOf(
                "mode" to mode,
                "described" to described(m).path,
                "manifest" to manifest(m),
                "out" to if (m.isApp) update.path else part(mode, m),
                "report" to if (m.isApp) report.path else part(mode, m) + ".txt",
            ) +
                (if (m.isApp) universal else emptyList()) +
                if (mode != "dev") emptyList()
                else listOf("refreshed" to File(dir, "${m.name}.refreshed").path)
        }
        return messages
    }

    /** Modules without the plugin that the last update has changed. Gradle refuses them. */
    fun changedLibraries(): List<String> {
        fun classes(mode: String, m: Source) =
            File(dir, "$mode/${m.name}").let { all ->
                all.walk()
                    .filter { it.extension == "class" }
                    .associate { it.relativeTo(all).path to it.readBytes().toList() }
            }
        return modules
            .filter { !it.hasPlugin }
            .filter { classes("host", it) != classes("patch", it) }
            .map { it.name }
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
        val root = File(dir, mode).apply { deleteRecursively() }
        val keys = HashMap<String, String>()
        for (m in modules) {
            val behind = behind(m, modules)
            val own = if (m.hasPlugin && options != null) options(m) else null
            val list = File(root, "${m.name}.modules")
            if (own != null) writeModules(list, m, modules, mode, root)
            fun make() {
                val sources = writeSources(m, root)
                if (m.hasPlugin) generate(m, sources)
                val isOther = Compiler.hasOtherPlugin && mode in listOf("host", BY_RELEASE)
                val plugin = if (isOther) Compiler.OTHER_PLUGIN else Compiler.PLUGIN
                val arguments = own?.let { arguments(m, it, list, root, plugin) }.orEmpty()
                val visible = visible(m, modules).map { File(root, it.name) }
                // on the JVM the name is a part of the names of internal members
                // other modules and Java code need the classes
                val onlyManifest = mode == BY_THIS && m.isApp && javaIn(sources).isEmpty()
                val all =
                    arguments +
                        listOf("-module-name", m.name) +
                        if (onlyManifest) OnlyManifest.ARGUMENTS else emptyList()
                val (success, messages) =
                    Compiler.compile(sources, File(root, m.name), all, visible)
                if (!success) throw Failure(messages)
                compileJava(sources, File(root, m.name), visible)
            }
            try {
                if (!isShared || m.isApp) make()
                else {
                    val seen = (behind + visible(m, modules)).distinct().map { keys[it.name] }
                    val key =
                        listOf(m.name, m.code, seen, own).toString() +
                            (if (own == null) "" else list.readText()) +
                            (if (own == null || mode in HOSTS) mode
                            else File(manifest(m)).readText())
                    keys[m.name] = sha(key.replace(dir.path, ""))
                    share(keys.getValue(m.name), files(m, mode, root), ::make)
                }
            } catch (e: Failure) {
                failed(e.messages)
                return root
            }
        }
        return root
    }

    private class Failure(val messages: String) : Exception()

    /** What a compilation of [m] makes, by names that are the same in every app. */
    private fun files(m: Source, mode: String, root: File) =
        mapOf("classes" to File(root, m.name)) +
            when {
                !m.hasPlugin || mode == "native" -> emptyMap()
                mode == "host" -> mapOf("manifest" to File(manifest(m)))
                mode in HOSTS -> mapOf("manifest" to File(described(m), "$mode.manifest"))
                else -> listOf("", ".txt").associate { "part$it" to File(part(mode, m) + it) }
            }

    /** Does [make] only for the first app with this [key], the others get copies of the [files]. */
    private fun share(key: String, files: Map<String, File>, make: () -> Unit) {
        var isFirst = false
        val made =
            SHARED.computeIfAbsent(key) {
                lazy {
                    make()
                    isFirst = true
                    val folder = kotlin.io.path.createTempDirectory("overdub-shared").toFile()
                    Runtime.getRuntime().addShutdownHook(Thread { folder.deleteRecursively() })
                    for ((name, file) in files) file.copyRecursively(File(folder, name))
                    folder
                }
            }
        val folder = made.value
        if (!isFirst)
            for ((name, file) in files) File(folder, name).copyRecursively(file, overwrite = true)
    }

    private fun writeSources(m: Source, root: File): File {
        val sources = File(root, "${m.name}.src").apply { mkdirs() }
        val files = m.code.split(Regex("(?m)^ *// FILE: "))
        File(sources, "${m.file}.kt").writeText(Build.HEADER + files.first())
        for (file in files.drop(1)) {
            val name = file.substringBefore('\n').trim()
            if (name.startsWith("composeResources/")) {
                writeResource(m, file, listOf(File(root, "${m.name}.resources")), root)
                continue
            }
            val ownHeader = "\npackage " in file || name.endsWith(".java")
            val header = if (ownHeader) emptyList() else listOf(Build.HEADER)
            val (first, code) =
                file.lines().drop(1).partition { it.trimStart().startsWith("@file:") }
            File(sources, name)
                .also { it.parentFile.mkdirs() }
                .writeText((first + header + code).joinToString("\n"))
        }
        return sources
    }

    private fun javaIn(sources: File) =
        sources.walk().filter { it.extension == "java" }.sortedBy { it.name }.toList()

    private fun compileJava(sources: File, out: File, modules: List<File>) {
        val files = javaIn(sources).map { it.path }.ifEmpty { null } ?: return
        val classpath = (listOf(out) + modules + Compiler.LIBRARIES).joinToString(":") { it.path }
        val code =
            ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, "-cp", classpath, "-d", out.path, *files.toTypedArray())
        check(code == 0) { "the Java code does not compile" }
    }

    /** Where Compose puts it for the compiler and in the app. */
    private fun writeResource(m: Source, file: String, prepared: List<File>, root: File) {
        val path = file.substringBefore('\n').trim().removePrefix("composeResources/")
        val inApp = checkNotNull(PLACE.find(m.code)) { "no Res in ${m.name}" }.groupValues[1]
        for (f in prepared + File(root, "${m.name}/composeResources/$inApp")) File(f, path)
            .also { it.parentFile.mkdirs() }
            .writeText(file.substringAfter('\n').trimEnd())
    }

    /** Tells the plugin which modules are behind [m], and who uses them without the plugin. */
    private fun writeModules(
        list: File,
        m: Source,
        all: List<Source>,
        mode: String,
        root: File,
    ) {
        val behind = behind(m, all)
        fun file(x: Source) =
            when (mode) {
                "host" -> manifest(x)
                in HOSTS -> File(described(x), "$mode.manifest").path
                else -> part(mode, x)
            }
        list.parentFile.mkdirs()
        list.writeText(
            behind
                .filter { it.hasPlugin }
                .joinToString("") { x ->
                    val users = behind.filter { !it.hasPlugin && x in behind(it, all) }
                    file(x) + "\t" + users.joinToString(",") { it.name } + "\n"
                } +
                (visible(m, all) - behind.toSet())
                    .filter { it.hasPlugin }
                    .joinToString("") { file(it) + "\t\tcompileOnly\n" } +
                behind
                    .filter { m.isApp && !it.hasPlugin }
                    .joinToString("") { "${File(root, it.name)}\t${it.name}\tclasses\n" } +
                if (m.isApp) more.joinToString("") { "$it\n" } else ""
        )
    }

    private fun arguments(
        m: Source,
        options: List<Pair<String, String>>,
        list: File,
        root: File,
        plugin: String,
    ): List<String> {
        val host = listOf("host" to m.hostName, "modules" to list.path)
        val resources = "resources" to File(root, "${m.name}.resources").path
        val contents = File(root, "${m.name}.contents")
        contents.writeText(
            javaIn(File(root, "${m.name}.src")).joinToString("") {
                "file '${it.name}' ${it.readText().hashCode()}\n"
            }
        )
        return Compiler.overdubArguments(
            options +
                resources +
                ("contents" to contents.path) +
                host +
                if (m.isApp) emptyList() else listOf("part" to m.name),
            host + ("defaults" to "off") + if (m.isApp) API.map { "api" to it } else emptyList(),
            plugin,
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
        val inline = if (isShared) emptyList() else listOf("Stdlib.kt", "Coroutines.kt")
        val files = if (m.showsFiles) listOf("Resources.kt", "ResourceFiles.kt") else emptyList()
        for (name in inline + "Compose.kt" + files) File(sources, name)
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

    /** As if the store build were from a version that could not save entries of enums yet. */
    fun forgetSavedEntries() {
        for (m in modules.filter { it.hasPlugin }) File(manifest(m)).let { file ->
            file.writeText(file.readLines().filter { it != "T\tsavedEntries" }.joinToString("\n"))
        }
    }

    /** What the last update says about the saved state. */
    fun saved(): String? =
        loader(host).use { Compiler.install(it, update.readBytes(), "sample.Host") }

    /** @param classes the directory with the classes of all modules */
    fun loader(classes: File, libraries: List<File> = Compiler.LIBRARIES): URLClassLoader {
        val all = modules.map { File(classes, it.name) }
        return Compiler.classLoader(all.last(), all.dropLast(1) + libraries)
    }

    companion object {
        private const val BY_RELEASE = "release"
        private const val BY_THIS = "this"

        /** Store builds: the one that users have, and two that only describe the new source. */
        private val HOSTS = setOf("host", BY_RELEASE, BY_THIS)

        /** Only the app offers it. The updates of the other modules use it as well. */
        private val API =
            Build.API +
                listOf("kotlin/lazy", "kotlin/Lazy", "kotlin/String", "kotlinx.coroutines/yield") +
                listOf("listOf", "joinToString", "plus", "take").map { "kotlin.collections/$it" }

        private val HEAD = Regex("""(MODULE|PLAIN): (\w+)(?:\((.*)\))?""")

        /** In a module that does not ask updates for files, although it shows some. */
        const val NO_WRAPPERS = "// no wrappers"

        /** Folders with compiled modules, see [share]. */
        private val SHARED = ConcurrentHashMap<String, Lazy<File>>()

        private val PLACE = Regex("\"composeResources/([^/\"]+)/")

        private val TEXTS =
            Build.TEXTS.replace(
                "\n    override",
                "\n    override val takesTexts: Boolean get() = true\n    override",
            )

        const val HOST =
            """@file:OptIn(at.quickme.overdub.OverdubCompilerApi::class)
package sample
import at.quickme.overdub.OverdubHost
object Host : OverdubHost() {
    override val hostId: String get() = ""
    override val inventory: String get() = ""
    override val nFns: Int get() = 0
    override val part: String get() = ""
    override val uses: List<OverdubHost> get() = emptyList()
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
}
"""
    }
}
