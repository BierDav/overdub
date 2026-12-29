package at.quickme.overdub.server

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RecentApksTest {
    private val directory = Files.createTempDirectory("recent").toFile()
    private val loaded = mutableListOf<String>()

    @AfterTest
    fun delete() {
        directory.deleteRecursively()
    }

    private suspend fun RecentApks.size(id: String, size: Int = 40) =
        use(
            id,
            size.toLong(),
            { file ->
                val others = directory.listFiles().orEmpty().sumOf { it.length() }
                assertTrue(others == 0L || others + size <= 100, "there is room before it comes")
                loaded += id
                file.writeBytes(ByteArray(size))
            },
        ) {
            it.length()
        }

    private fun names() = directory.list().orEmpty().toSet()

    @Test
    fun `the disk never fills up`() = runBlocking {
        File(directory, "from-a-crash").writeBytes(ByteArray(500))
        val recent = RecentApks(directory, limit = 100)
        assertEquals(emptySet(), names())
        recent.size("a")
        recent.size("b")
        recent.size("a")
        recent.size("c")
        assertEquals(setOf("a", "c"), names(), "b was not used for the longest time")
        assertEquals(500, recent.size("large", 500), "it still works without a copy")
        assertEquals(emptySet(), names())
        assertEquals(listOf("a", "b", "c", "large"), loaded)
    }

    @Test
    fun `a copy is only used while it is whole`() = runBlocking {
        val recent = RecentApks(directory, limit = 100)
        assertFails {
            recent.use(
                "a",
                3,
                {
                    it.writeBytes(ByteArray(3))
                    error("The connection was lost")
                },
            ) {}
        }
        assertEquals(emptySet(), names())
        assertEquals(40, recent.size("a"))
        File(directory, "a").delete()
        assertEquals(40, recent.size("a"))

        val upload = Files.createTempFile("upload", ".apk").toFile()
        upload.writeBytes(ByteArray(50))
        recent.add("b", upload)
        assertEquals(50, recent.size("b"))
        recent.forget(listOf("b"))
        recent.add("b", upload) // it is gone, but the APK was published
        assertEquals(setOf("a"), names())
        assertEquals(listOf("a", "a"), loaded)
    }
}
