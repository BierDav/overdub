package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Options
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.compiler.parts.PartFile
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.PrintStream
import java.security.MessageDigest
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.messages.MessageRenderer
import org.jetbrains.kotlin.cli.common.messages.PrintingMessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services

/** Entry point in Gradle's isolated compiler class loader. Only JDK types cross the boundary. */
object DevCompiler {
    private const val PREFIX = "plugin:at.quickme.overdub:"

    @JvmStatic
    fun compare(arguments: File, output: File, cache: File, verbose: Boolean): String? {
        val command = DataInputStream(arguments.inputStream().buffered()).use { input ->
            buildList {
                while (input.available() > 0) add(input.readNBytes(input.readInt()).decodeToString())
            }.toTypedArray()
        }
        val compiler = K2JVMCompiler()
        fun arguments() = compiler.createArguments().also { compiler.parseArguments(command, it) }
        val args = arguments()
        val options = Options()
        for (x in args.pluginOptions.orEmpty()) if (x.startsWith(PREFIX)) {
            val value = x.removePrefix(PREFIX)
            options.main[value.substringBefore('=')] = value.substringAfter('=')
        }
        val o = options.main
        val out = File(o.getValue("out"))
        output.mkdirs()
        cache.mkdirs()
        val files = args.freeArgs.filter { it.endsWith(".kt") }.associateWith { digest(File(it)) }
        val index = File(cache,"index")
        val saved = File(cache,"part")
        val sources = File(cache,"sources")
        val stamp = File(cache,"stamp")
        fun context(): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fun put(value: String) {
                digest.update(value.encodeToByteArray())
                digest.update(0)
            }
            put(digest(arguments))
            for (key in listOf("manifest","contents","modules","absent")) {
                val file = File(o.getValue(key))
                if (file.exists()) put(digest(file))
            }
            for (path in o["resources"].orEmpty().split(File.pathSeparator).filter { it.isNotEmpty() })
                for (file in File(path).walk().filter { it.isFile }.sorted()) {
                    put(file.path)
                    put(digest(file))
                }
            for (file in listOf(index,saved,sources)) put(digest(file))
            return digest.digest().toHexString()
        }
        val reusable = stamp.isFile && listOf(index,saved,sources).all { it.isFile } &&
            stamp.readText() == context()
        stamp.delete()
        val old = if (reusable) sources.readLines().associate { it.drop(65) to it.take(64) } else emptyMap()
        val dirty = files.filter { (path, hash) -> hash != old[path] }.keys
        fun info(message: String) { if (verbose) println("[overdub] $message") }
        val state = if (reusable && files.keys == old.keys) DevState.read(index) else null
        val eligible = state != null && state.dependenciesMatch(options.modules)
        fun finish() {
            if (index.isFile && saved.isFile) {
                sources.writeText(files.entries.joinToString("") { (path, hash) -> "$hash $path\n" })
                stamp.writeText(context())
            }
        }
        if (eligible && dirty.isEmpty()) {
            val part = PartFile.read(saved, Manifest(File(o.getValue("manifest")).readLines()))
            if (part.exports.name.isNotEmpty()) {
                info("unchanged exports, reusing ${part.exports.name}")
                saved.copyTo(out, overwrite = true)
                finish()
                return null
            }
            if (state!!.relink(part, options)) {
                info("linked new parts without compiling the app")
                finish()
                return null
            }
        }
        fun compile(selected: Set<String>?): String? {
            val a = arguments()
            a.useMetadataOnIncrementalClasspath = false
            a.pluginOptions = a.pluginOptions.orEmpty().filterNot { it == PREFIX + "comparison=classes" }
                .plus(PREFIX + "comparison=" + cache.path)
                .plus(if (selected == null) emptyList() else listOf(PREFIX + "subset=1")).toTypedArray()
            if (selected != null) {
                a.freeArgs = a.freeArgs.filter { it !in files || it in selected }
                a.fragmentSources = a.fragmentSources.filter { it.substringAfter(':') in selected }.toTypedArray()
                a.commonSources = a.commonSources.filter { it in selected }.toTypedArray()
                a.classpath = a.classpath + File.pathSeparator + a.destination
                a.friendPaths = (a.friendPaths.orEmpty().toList() + checkNotNull(a.destination)).toTypedArray()
            }
            val temp = File(cache,"classes")
            a.destination = temp.path
            val messages = ByteArrayOutputStream()
            val collector = PrintingMessageCollector(PrintStream(messages), MessageRenderer.PLAIN_FULL_PATHS, false)
            return try {
                val code = compiler.exec(collector, Services.EMPTY, a)
                if (code != ExitCode.OK) messages.toString() else null
            } finally {
                temp.deleteRecursively()
            }
        }
        if (eligible && dirty.isNotEmpty()) {
            val selected = state!!.sourcesFor(dirty)
            info("comparing ${selected.size} of ${files.size} sources, edited ${dirty.joinToString()}")
            val result = compile(selected)
            if (result == null && File(cache,"merged").delete()) {
                finish()
                return null
            }
            if (result != null) info("partial comparison failed: " + result.take(500))
        }
        info("full module comparison: " + when {
            !reusable -> "no valid cache for these inputs"
            state == null -> "source set changed"
            !eligible -> "dependency changed"
            else -> "cannot prove a body-only change"
        })
        index.delete()
        File(cache,"merged").delete()
        val result = compile(null)
        if (result == null) finish()
        return result
    }

    private fun digest(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
}
