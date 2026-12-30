package at.quickme.overdub.compiler

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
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
}
