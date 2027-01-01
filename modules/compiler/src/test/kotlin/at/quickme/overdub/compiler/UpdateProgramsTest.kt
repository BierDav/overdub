package at.quickme.overdub.compiler

import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * Runs the programs in `src/test/updates`. Each is two versions in one file: `<<old|new>>` is `old`
 * in the installed app and `new` in the update. Its function `result()` has to return the same with
 * the update as in a native build of the new version, and also if the update replaces the whole
 * module and if everything is interpreted. With `// REFUSED: <text>` in the first line, the update
 * has to be refused with this text instead.
 *
 * `OVERDUB_UPDATES=<folder>` runs the programs in another folder.
 */
class UpdateProgramsTest {
    @TestFactory
    fun `an update behaves like a native build of the new version`(): List<DynamicTest> {
        val folder = File(System.getenv("OVERDUB_UPDATES") ?: "src/test/updates")
        val programs = folder.listFiles().orEmpty().filter { it.extension == "kt" }.sorted()
        assertNotEquals(0, programs.size, "no programs in $folder")
        val (part, parts) = System.getProperty("overdub.programs").split('/').map(String::toInt)
        require(part in 0..<parts) { "there is no part $part of $parts" }
        val mine = programs.filterIndexed { i, _ -> i % parts == part }
        return mine.map { DynamicTest.dynamicTest(it.nameWithoutExtension) { check(it) } }
    }

    private fun check(program: File) {
        val text = program.readText()
        val (old, new) = versions(text)
        assertNotEquals(old, new, "there is no <<old|new>> in $program")
        val app = Build(old, Build.DEFAULTS)
        app.compileHost()
        val refusal = text.lineSequence().first().substringAfter("// REFUSED: ", "")
        if (refusal != "") {
            assertContains(app.compilePatch(new, expectSuccess = false), refusal)
            return
        }
        app.compilePatch(new)
        val native =
            Build(new).run {
                compile(host)
                inTime { run(host, patched = false) }
            }
        val before = inTime { app.run(app.host, patched = false) }
        assertNotEquals(before, native, "the versions do the same, so this proves nothing")
        assertEquals(native, inTime { app.run(app.host, patched = true) }, "with the update")
        app.compilePatch(new, full = true)
        assertEquals(native, inTime { app.run(app.host, patched = true) }, "with a full update")
        val all = Build(new)
        all.compile(all.host, "mode" to "force", "out" to all.patch.path)
        assertEquals(native, inTime { all.run(all.host, patched = true) }, "all interpreted")
    }

    /** What went wrong is a result as well, so that a crash shows next to what was expected. */
    private fun inTime(run: () -> String): String {
        val task = FutureTask {
            try {
                run()
            } catch (e: InvocationTargetException) {
                "threw " + e.targetException.stackTraceToString()
            }
        }
        Thread(task).apply { isDaemon = true }.start()
        return try {
            task.get(SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            "no result after $SECONDS s"
        }
    }

    private companion object {
        const val SECONDS = 60L
    }
}

private val MARK = Regex("<<((?:(?!>>|\\|)[\\s\\S])*)\\|((?:(?!>>)[\\s\\S])*)>>")

/** The installed app and the update in a [program] with `<<old|new>>`. */
internal fun versions(program: String): List<String> =
    listOf(1, 2).map { i -> MARK.replace(program) { it.groupValues[i] } }
