package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.patch.replace
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DevComparisonTest {
    private val source = "fun items() = listOf(1)"
    private val app = Build(source)
    private val cache = File(app.host.parentFile, "cache").apply { mkdirs() }
    private val module = arrayOf("part" to "core", "manifest" to app.manifest.path)

    private fun compare(code: String, vararg options: Pair<String, String>) {
        app.compile(
            File(cache, "classes"),
            *module,
            "mode" to "dev",
            "comparison" to cache.path,
            "out" to app.patch.path,
            "report" to File(cache, "report").path,
            *options,
            source = code,
        )
    }

    @Test
    fun `a different inferred element type cannot be merged as a body edit`() {
        app.compile(app.host, "mode" to "host", *module)
        compare(source)
        val merged = File(cache, "merged")
        val partial = "subset" to app.host.path
        compare("fun items() = listOf(2)", partial)
        assertTrue(merged.delete())
        compare("fun items() = listOf(\"2\")", partial)
        assertFalse(merged.exists())
    }

    /** The first comparison only gets the files that changed, and the others are still there. */
    @Test
    fun `a file that is not compared is not gone`() {
        val other = "\n// FILE: Other.kt\nval first = println(\"start\")"
        // so that the first file ends in the same way with and without the other one
        val end = "\n// FILE: End.kt\nconst val END = 1"
        val all = source + other + end
        app.compile(app.host, "mode" to "host", *module, source = all)
        compare(all)
        assertTrue(File(cache, "classes.src/Other.kt").delete())
        compare("fun items() = listOf(2)$end", "subset" to app.host.path)
        assertTrue(File(cache, "merged").exists())
    }

    @Test
    fun `a contract in a body is part of what callers see`() {
        val contract =
            """
            @OptIn(kotlin.contracts.ExperimentalContracts::class)
            fun known(x: Any?) {
                kotlin.contracts.contract { returns() implies (x is Int) }
            }
            """
                .trimIndent()
        app.compile(app.host, "mode" to "host", *module, source = contract)
        compare(contract)
        val exports = File(cache, "exports")
        val before = exports.readText()
        compare(contract.replace("x is Int", "x != null"))
        assertNotEquals(before, exports.readText())
    }

    @Test
    fun `callers see a change in the element type even with identical bodies`() {
        val ints = "fun items(): List<Int> = emptyList()"
        app.compile(app.host, "mode" to "host", *module, source = ints)
        compare(ints)
        val exports = File(cache, "exports")
        val before = exports.readText()
        compare(ints.replace("Int", "String"))
        assertNotEquals(before, exports.readText())
    }

    /** Windows refuses it with the same exception while somebody has the old file open. */
    @Test
    fun `an update that cannot be replaced for a moment is replaced after that`() {
        val folder = Files.createTempDirectory("overdub-replace").toFile()
        val (old, new) = listOf("dev", "cache").map { File(folder, it).apply { mkdir() } }
        val update = File(old, "update.ovd").apply { writeText("old") }
        val pending = File(new, "pending").apply { writeText("new") }
        try {
            old.setWritable(false)
            if (Files.isWritable(old.toPath())) return // Windows ignores it, and root may anyway
            assertFailsWith<AccessDeniedException> { pending.replace(update, patience = 50) }
            assertEquals("old", update.readText())
            val free = CompletableFuture.runAsync {
                Thread.sleep(200)
                old.setWritable(true)
            }
            pending.replace(update)
            free.join()
            assertEquals("new", update.readText())
        } finally {
            old.setWritable(true)
            folder.deleteRecursively()
        }
    }
}
