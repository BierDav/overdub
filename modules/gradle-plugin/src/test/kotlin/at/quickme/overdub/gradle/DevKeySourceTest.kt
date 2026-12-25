package at.quickme.overdub.gradle

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DevKeySourceTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-key").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    @Test
    fun `builds at the same time agree on one key`() {
        val threads = Executors.newFixedThreadPool(BUILDS)
        repeat(ROUNDS) { round ->
            val file = File(dir, "$round/dev.key")
            val start = CyclicBarrier(BUILDS)
            val build = Callable {
                start.await()
                publicKeyIn(file)
            }
            val keys = threads.invokeAll(List(BUILDS) { build }).map { it.get() }
            assertEquals(1, keys.toSet().size)
            assertEquals(listOf("dev.key"), file.parentFile.list()?.toList())
            // the secret half is in it
            val access = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
            assertEquals("rw-------", access)
        }
        threads.shutdown()
    }

    private companion object {
        const val BUILDS = 8
        const val ROUNDS = 200
    }
}
