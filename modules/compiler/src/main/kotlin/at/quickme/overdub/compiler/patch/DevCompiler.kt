package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Options
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.compiler.parts.PartFile
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.messages.MessageRenderer
import org.jetbrains.kotlin.cli.common.messages.PrintingMessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services

/** Entry point in Gradle's isolated compiler class loader. Only JDK types cross the boundary. */
object DevCompiler {
    @JvmStatic
    fun compare(
        arguments: File,
        output: File,
        cache: File,
        verbose: Boolean,
        compiled: Boolean,
    ): String? {
        output.mkdirs()
        cache.mkdirs()
        return Comparison(arguments, cache, verbose).run(compiled)
    }
}

/**
 * Puts this file in the place of [target]. Windows refuses that while somebody has the old one
 * open, even if only to ask for its time, as `overdub dev` does every few milliseconds. That is
 * over in a moment, so try again until [patience] milliseconds have passed.
 */
internal fun File.replace(target: File, patience: Long = 5_000) {
    val end = System.nanoTime() + patience * 1_000_000
    while (true) {
        try {
            Files.move(
                toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            return
        } catch (e: AccessDeniedException) {
            if (System.nanoTime() > end) throw e
            Thread.sleep(5)
        }
    }
}

/**
 * The ordinary Kotlin task has checked the sources, produced classes and maintained Kotlin's
 * incremental caches. Replay its arguments up to IR for just the files Overdub needs. Never put the
 * resulting classes on an app's classpath.
 */
private class Comparison(
    private val arguments: File,
    private val cache: File,
    private val verbose: Boolean,
) {
    private val command =
        DataInputStream(arguments.inputStream().buffered()).use { input ->
            buildList {
                while (input.available() > 0) add(
                    input.readNBytes(input.readInt()).decodeToString()
                )
            }
                .toTypedArray()
        }
    private val compiler = K2JVMCompiler()

    private fun parse() = compiler.createArguments().also { compiler.parseArguments(command, it) }

    private val args = parse()
    private val options =
        Options().apply {
            for (x in args.pluginOptions) if (x.startsWith(PREFIX)) {
                val value = x.removePrefix(PREFIX)
                main[value.substringBefore('=')] = value.substringAfter('=')
            }
        }

    private fun file(key: String) = File(options.main.getValue(key))

    private val output = file("out")
    private val pending = File(cache, "pending")
    private val exports = File(cache, "exports")
    private val files =
        args.freeArgs.filter { it.endsWith(".kt") }.associateWith { digest(File(it)) }
    private val index = File(cache, "index")
    private val saved = File(cache, "part")
    private val sources = File(cache, "sources")
    private val stamp = File(cache, "stamp")
    private val merged = File(cache, "merged")

    private fun info(message: String) {
        if (verbose) println("[overdub] $message")
    }

    /** Check all files together before reading any counts or paths from them. */
    private fun context(): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun put(value: String) {
            hash.update(value.encodeToByteArray())
            hash.update(0)
        }
        put(digest(arguments))
        put(digest(File(DevCompiler::class.java.protectionDomain.codeSource.location.toURI())))
        for (key in listOf("manifest", "contents", "modules", "absent")) {
            val file = file(key)
            if (file.exists()) put(digest(file))
        }
        // The JVM linker keys erase some Kotlin types. Include the declarations of every
        // upstream module even when its part and the caller's own sources are unchanged.
        for (line in file("modules").readLines()) {
            val columns = line.split('\t')
            if (columns.getOrNull(2) == "classes") continue
            val view = File(File(columns.first()).parentFile, "exports")
            put(view.readText().substringBefore('\n'))
        }
        for (path in
            options.main["resources"].orEmpty().split(File.pathSeparator).filter {
                it.isNotEmpty()
            }) for (file in File(path).walk().filter { it.isFile }.sorted()) {
            put(file.path)
            put(digest(file))
        }
        for (file in listOf(index, saved, sources)) put(digest(file))
        if (exports.isFile) put(digest(exports))
        return hash.digest().toHexString()
    }

    /** No valid stamp while a compiler, linker or interrupted build can leave partial output. */
    fun run(compiled: Boolean): String? {
        if (compiled && takeInitial()) return finish()
        val reusable =
            stamp.isFile &&
                listOf(index, saved, sources).all { it.isFile } &&
                stamp.readText() == context()
        stamp.delete()
        merged.delete()
        pending.delete()
        options.main["out"] = pending.path
        val old =
            if (reusable) sources.readLines().associate { it.drop(65) to it.take(64) }
            else emptyMap()
        val dirty = files.filter { (path, hash) -> hash != old[path] }.keys
        val state = if (reusable && files.keys == old.keys) DevState.read(index) else null
        val eligible = state != null && state.dependenciesMatch(options.modules)
        if (eligible && dirty.isEmpty() && reuse(checkNotNull(state))) return finish()
        if (eligible && dirty.isNotEmpty()) {
            val selected = checkNotNull(state).sourcesFor(dirty)
            info(
                "comparing ${selected.size} of ${files.size} sources, edited ${dirty.joinToString()}"
            )
            val result = compile(selected)
            if (result == null && merged.delete()) return finish()
            if (result != null) info("partial comparison failed: " + result.take(500))
        }
        info(
            "full module comparison: " +
                when {
                    !reusable -> "no valid cache for these inputs"
                    state == null -> "source set changed"
                    !eligible -> "dependency changed"
                    else -> "cannot prove a body-only change"
                }
        )
        index.delete()
        merged.delete()
        exports.delete()
        pending.delete()
        return compile(null) ?: finish()
    }

    /**
     * The current Kotlin task saw the whole module. Take its comparison after the backend has
     * succeeded, provided no editor save raced the compile. A task skipped by Gradle cannot supply
     * this result, even if a previous build stopped between the two tasks.
     */
    private fun takeInitial(): Boolean {
        val initial = file("initial")
        if (!File(initial, "pending").isFile) return false
        if (File(initial, "sources").readLines().associate { it.drop(65) to it.take(64) } != files)
            return false
        stamp.delete()
        for (target in listOf(index, saved, exports, pending)) {
            val source = File(initial, target.name)
            if (source.isFile)
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            else target.delete()
        }
        val report = File(initial, "report")
        if (report.isFile) report.copyTo(file("report"), overwrite = true)
        info("reused full Kotlin compilation")
        return true
    }

    private fun finish(): String? {
        if (index.isFile && saved.isFile) {
            sources.writeText(files.entries.joinToString("") { (path, hash) -> "$hash $path\n" })
            stamp.writeText(context())
        }
        if ("part" in options.main) {
            val view = File(output.parentFile, "exports")
            if (index.isFile && exports.isFile) exports.copyTo(view, overwrite = true)
            else {
                // No index to distinguish bodies from declarations. Any edit may affect callers.
                view.writeText(Manifest.idOf(listOf(digest(pending)), files.map { it.toString() }))
            }
        }
        // The CLI watches the update while Gradle runs. Never expose a speculative comparison.
        pending.replace(output)
        return null
    }

    private fun reuse(state: DevState): Boolean {
        val part = PartFile.read(saved, Manifest(file("manifest").readLines()))
        if (DevState.missesSite(part, options.modules)) return false
        if ("part" in options.main) {
            info("unchanged exports, reusing " + options.main["part"])
            saved.copyTo(file("out"), overwrite = true)
            return true
        }
        if (!state.relink(part, options)) return false
        info("linked new parts without compiling the app")
        return true
    }

    private fun compile(selected: Set<String>?): String? {
        val a = parse()
        // The metadata tracker belongs to Kotlin's incremental runner. This pass only reads IR.
        a.useMetadataOnIncrementalClasspath = false
        a.pluginOptions =
            a.pluginOptions
                .filterNot { it.startsWith(PREFIX + "initial=") || it.startsWith(PREFIX + "out=") }
                .plus(PREFIX + "out=" + pending.path)
                .plus(PREFIX + "comparison=" + cache.path)
                .plus(
                    if (selected == null) emptyList()
                    else listOf(PREFIX + "subset=" + a.destination)
                )
                .toTypedArray()
        if (selected != null) {
            a.freeArgs = a.freeArgs.filter { it !in files || it in selected }
            a.fragmentSources =
                a.fragmentSources.filter { it.substringAfter(':') in selected }.toTypedArray()
            a.commonSources = a.commonSources.filter { it in selected }.toTypedArray()
            a.classpath = a.classpath + File.pathSeparator + a.destination
            a.friendPaths = (a.friendPaths.toList() + checkNotNull(a.destination)).toTypedArray()
        }
        val temp = File(cache, "classes")
        a.destination = temp.path
        val messages = ByteArrayOutputStream()
        val collector =
            PrintingMessageCollector(PrintStream(messages), MessageRenderer.PLAIN_FULL_PATHS, false)
        return try {
            val code = compiler.exec(collector, Services.EMPTY, a)
            if (code != ExitCode.OK) messages.toString() else null
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun digest(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()

    private companion object {
        const val PREFIX = "plugin:at.quickme.overdub:"
    }
}
