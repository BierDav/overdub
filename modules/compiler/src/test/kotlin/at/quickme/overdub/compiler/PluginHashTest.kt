package at.quickme.overdub.compiler

import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import org.junit.jupiter.api.Assumptions.assumeTrue

/** A hash of nothing in a store build would refuse every update of it. */
class PluginHashTest {
    private val dir = createTempDirectory("overdub-hash").toFile()

    @Test
    fun `the code of the plugin is not there`() {
        assertFailsWith<IOException> { hashOf(File(dir, "plugin.jar")) }
        assertFailsWith<IOException> { hashOf(dir) }
        val empty = File(dir, "empty.jar").apply { createNewFile() }
        assertFailsWith<IOException> { hashOf(empty) }
        assertFailsWith<IOException> { hashOf(dir) }
    }

    @Test
    fun `a folder that cannot be read is no empty one`() {
        File(dir, "a.class").writeText("a")
        val inner = File(dir, "inner").apply { mkdir() }
        File(inner, "b.class").writeText("b")
        val whole = hashOf(dir)
        // Apps in a store have this value. If it changes, they lose their updates.
        assertEquals("fb8e20fc2e4c3f24", whole)
        assumeTrue(inner.setReadable(false) && inner.listFiles() == null)
        try {
            assertFailsWith<IOException> { hashOf(dir) }
        } finally {
            inner.setReadable(true)
        }
        assertEquals(whole, hashOf(dir))
        File(inner, "b.class").writeText("c")
        assertNotEquals(whole, hashOf(dir))
    }
}
