package at.quickme.overdub.compiler

import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs the programs that JetBrains tests the Kotlin compiler with and those in `programs`, once as
 * native code and once with every function interpreted. `known-failures.txt` lists the ones that do
 * not work yet: a new failure fails this test, and so does an entry that works by now.
 */
class ConformanceTest {
    private val corpora =
        System.getProperty("overdub.conformance.programs").split(File.pathSeparator).map(::File)
    private val helpers = File(System.getProperty("overdub.conformance.helpers"))
    private val known = File(System.getProperty("overdub.conformance.known"))
    private val report = File(System.getProperty("overdub.conformance.report"))
    private val threads = Integer.getInteger("overdub.conformance.threads", 4)
    private val filter = System.getProperty("overdub.conformance.filter").orEmpty().split(',')
    private val work = kotlin.io.path.createTempDirectory("overdub-conformance").toFile()

    private sealed interface Outcome {
        data object Passed : Outcome

        /** Overdub does something else than Kotlin. */
        data class Failed(val why: String) : Outcome

        /** Does not even return OK without Overdub, for example because of its package. */
        data class Unusable(val why: String) : Outcome
    }

    private val outcomes = ConcurrentHashMap<String, Outcome>()
    private val interpreted = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val untranslated = ConcurrentHashMap<String, String>()

    @Test
    fun `interpreted programs behave like native ones`() {
        val (skipped, usable) =
            corpora
                .flatMap { dir ->
                    dir.walkTopDown()
                        .filter { it.extension == "kt" }
                        .map {
                            val path = it.relativeTo(dir).invariantSeparatorsPath
                            val folder = if (dir.name == BoxProgram.INLINE) "${dir.name}/" else ""
                            folder + path to it.readText()
                        }
                }
                .map { (path, source) -> BoxProgram(path, source) }
                .filter { selected(it.path) }
                .sortedBy { it.path }
                .partition { it.skipped != null }
        assertTrue(usable.isNotEmpty(), "no programs in $corpora")

        val batches =
            usable.groupBy { it.hasLibrary to it.arguments }.values.flatMap { it.chunked(BATCH) }
        // Preserve the original compilation units. A changed grouping can change which programs
        // compile together, including the fallback that reruns a failed batch in smaller groups.
        val shard = System.getProperty("overdub.conformance.shard")?.toInt()
        require(shard == null || shard in 0..1)
        val (mine, other) = batches.withIndex().partition { shard == null || it.index % 2 == shard }
        assertTrue(mine.isNotEmpty(), "empty conformance shard")
        val pool = Executors.newFixedThreadPool(threads)
        try {
            pool.invokeAll(mine.map { (_, programs) -> Callable { batch(programs) } }).forEach {
                it.get()
            }
        } finally {
            pool.shutdownNow()
            work.deleteRecursively()
        }

        val failed = outcomes.filterValues { it is Outcome.Failed }.toSortedMap()
        writeReport(skipped, failed)
        // Ignore only cases actually assigned elsewhere. A removed or unexpectedly skipped known
        // failure must still fail the check.
        val elsewhere = other.flatMapTo(hashSetOf()) { (_, programs) -> programs.map { it.path } }
        val expected =
            known.readLines().filter {
                it.isNotBlank() && !it.startsWith("#") && selected(it) && it !in elsewhere
            }
        val new = failed.filterKeys { it !in expected }
        assertEquals(
            "",
            new.entries.joinToString("\n") { "${it.key}: ${it.value}" },
            "new failures",
        )
        assertEquals(
            emptyList(),
            expected.filter { it !in failed },
            "these work now, remove them from ${known.name}",
        )
    }

    private fun selected(path: String) = filter.any { it in path }

    /** Compiles [programs] as one module. Programs that do not fit in there run alone. */
    private fun batch(programs: List<BoxProgram>) {
        if (programs.size == 1) return alone(programs.single())
        val dir = kotlin.io.path.createTempDirectory(work.toPath(), "batch").toFile()
        val mains =
            programs.withIndex().associate { (i, p) ->
                p to p.write(File(dir, "src/t$i"), File(dir, "library/src/t$i"), "t$i")
            }
        val app = App(dir, programs[0])
        val result = app.compile()
        if (!result.success) {
            dir.deleteRecursively()
            val named =
                Regex("/src/t(\\d+)/").findAll(result.messages).mapTo(HashSet()) {
                    it.groupValues[1].toInt()
                }
            val (bad, good) = programs.withIndex().partition { it.index in named }
            if (bad.isEmpty()) programs.chunked((programs.size + 1) / 2).forEach(::batch)
            else {
                bad.forEach { alone(it.value) }
                if (good.isNotEmpty()) batch(good.map { it.value })
            }
            return
        }
        app.count(programs)
        val native = app.run(mains, patched = false)
        val (usable, others) = programs.partition { native[it] == "OK" }
        val patched = app.run(mains.filterKeys { it in usable }, patched = true)
        for (p in usable) outcomes[p.path] = outcome(patched.getValue(p))
        dir.deleteRecursively()
        others.forEach(::alone)
    }

    private fun alone(program: BoxProgram) {
        val dir = kotlin.io.path.createTempDirectory(work.toPath(), "alone").toFile()
        val sources = File(dir, "src/program")
        val main = mapOf(program to program.write(sources, File(dir, "library/src/program"), null))
        val app = App(dir, program)
        val result = app.compile()
        val native = if (result.success) app.run(main, patched = false).getValue(program) else null
        outcomes[program.path] =
            if (native == "OK") {
                app.count(listOf(program))
                outcome(app.run(main, patched = true).getValue(program))
            } else {
                // is it Overdub's fault?
                val copy = File(dir, "plain")
                val plain = App(copy, program)
                program.write(
                    File(copy, "src/program"),
                    File(copy, "library/src/program"),
                    null,
                )
                val compiled = plain.compile(overdub = false)
                val expected =
                    if (compiled.success) plain.run(main, patched = false).getValue(program)
                    else compiled.messages.lineSequence().first()
                if (expected != "OK") Outcome.Unusable(expected)
                else Outcome.Failed("store build: " + (native ?: summary(result.messages)))
            }
        dir.deleteRecursively()
    }

    private fun outcome(result: String) =
        if (result == "OK") Outcome.Passed else Outcome.Failed(result)

    private inner class App(private val dir: File, private val program: BoxProgram) {
        private val classes = File(dir, "classes")
        private val patch = File(dir, "patch.bin")
        private val library = File(dir, "library").takeIf { program.hasLibrary }
        private val part = File(dir, "library/part.bin")

        fun compile(overdub: Boolean = true): Compiler.Result {
            if (library != null) {
                val result = compile(library, "LibraryHost", overdub, "part" to "library")
                if (!result.success) return result
            }
            return compile(dir, "Host", overdub)
        }

        private fun compile(
            dir: File,
            hostName: String,
            overdub: Boolean,
            vararg options: Pair<String, String>,
        ): Compiler.Result {
            val isLibrary = dir == library
            val sources = File(dir, "src").apply { mkdirs() }
            val libraries =
                listOfNotNull(library?.let { File(it, "classes") }?.takeIf { !isLibrary })
            if (library == null || isLibrary)
                helpers.copyRecursively(File(sources, "helpers"), overwrite = true)
            var arguments = program.arguments
            if (overdub) {
                File(sources, "Host.kt")
                    .writeText(Modules.HOST.replace("object Host", "object $hostName"))
                for (name in listOf("Stdlib.kt", "Coroutines.kt", "Compose.kt")) {
                    val text = File(Compiler.TEMPLATES, name).readText()
                    val own = if (isLibrary) "package $TEMPLATES.library" else "package $TEMPLATES"
                    File(sources, name).writeText(text.replace("package $TEMPLATES", own))
                }
                val list = File(dir, "modules.txt")
                list.writeText(if (libraries.isEmpty()) "" else "${part.path}\n")
                val out = if (isLibrary) part else patch
                val host = listOf("host" to "sample.$hostName", "modules" to list.path)
                arguments +=
                    Compiler.overdubArguments(
                        listOf("mode" to "force", "out" to out.path) + host + options,
                        host + listOf("defaults" to "off", "libraries" to "off"),
                    )
            }
            return Compiler.compile(sources, File(dir, "classes"), arguments, libraries)
        }

        /** Notes how many functions are in the update; the others would prove nothing. */
        fun count(programs: List<BoxProgram>) {
            val files = listOfNotNull(patch, part.takeIf { library != null })
            val lines = files.map { File(it.path + ".info").readLines() }
            val counts = lines.map { l ->
                Regex("good=(\\d+) of=(\\d+)").find(l[0])!!.groupValues.drop(1).map(String::toInt)
            }
            interpreted[programs[0].path] = counts.sumOf { it[0] } to counts.sumOf { it[1] }
            for (l in lines.flatten()) if (l.startsWith("NOT ")) {
                val key = l.removePrefix("NOT ").substringBefore(": ")
                val i = Regex("\\bt(\\d+)[./]").find(key)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val program = if (programs.size == 1) programs[0] else programs[i]
                untranslated["${program.path} $key"] = l.substringAfter(": ")
            }
        }

        fun run(mains: Map<BoxProgram, String>, patched: Boolean): Map<BoxProgram, String> =
            Compiler.classLoader(
                    classes,
                    listOfNotNull(library?.let { File(it, "classes") }) + Compiler.LIBRARIES,
                )
                .use { loader ->
                    if (patched) Compiler.install(loader, patch.readBytes(), "sample.Host")
                    mains.mapValues { (_, main) -> box(loader, main) }
                }
    }

    private fun box(loader: ClassLoader, main: String): String {
        val task = FutureTask {
            try {
                loader.loadClass(main).getMethod("box").invoke(null) as String
            } catch (e: InvocationTargetException) {
                summary(e.targetException.toString())
            } catch (e: ReflectiveOperationException) {
                summary(e.toString())
            } catch (e: LinkageError) {
                summary(e.toString())
            }
        }
        val thread = Thread(null, task, main, STACK)
        thread.isDaemon = true
        // kotlin.test looks there for its asserter and would find the one of this test
        thread.contextClassLoader = loader
        thread.start()
        return try {
            task.get(SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            "no result after $SECONDS s"
        }
    }

    private fun summary(text: String): String {
        val cause = text.substringAfter("The root cause ", "")
        val lines = cause.ifEmpty { text }.lineSequence()
        return lines.take(if (cause.isEmpty()) 3 else 6).joinToString(" ").take(600)
    }

    private fun writeReport(skipped: List<BoxProgram>, failed: Map<String, Outcome>) {
        val unusable = outcomes.filterValues { it is Outcome.Unusable }.toSortedMap()
        val good = interpreted.values.sumOf { it.first }
        val all = interpreted.values.sumOf { it.second }
        report.parentFile.mkdirs()
        report.writeText(
            buildString {
                appendLine("${outcomes.values.count { it == Outcome.Passed }} passed")
                appendLine("${failed.size} failed")
                appendLine("$good of $all functions interpreted")
                appendLine("${unusable.size} do not return OK here without Overdub either")
                for ((why, l) in skipped.groupBy { it.skipped }) appendLine(
                    "${l.size} skipped: $why"
                )
                appendLine("\n# failed")
                for ((path, o) in failed) appendLine("$path\t${(o as Outcome.Failed).why}")
                appendLine("\n# functions that stayed native")
                for ((key, why) in untranslated.toSortedMap()) appendLine("$key\t$why")
                appendLine("\n# unusable")
                for ((path, o) in unusable) appendLine("$path\t${(o as Outcome.Unusable).why}")
            }
        )
        println(report.readLines().takeWhile { it.isNotEmpty() }.joinToString("\n"))
    }

    private companion object {
        const val BATCH = 60
        const val SECONDS = 20L
        const val STACK = 4L * 1024 * 1024
    }
}
