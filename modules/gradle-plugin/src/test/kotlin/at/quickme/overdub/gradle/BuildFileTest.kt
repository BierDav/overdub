package at.quickme.overdub.gradle

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder

/** Mistakes in the build file that an app in the store would keep for good. */
class BuildFileTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-build-file").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    @Test
    fun `an app would never ask such a server`() {
        val good =
            listOf("", "https://example.com/shop", "http://localhost:8080/shop", "http://10.0.2.2")
        good.forEach(::checkServer)
        assertEquals(listOf(false, false, true, true), good.map(::isLocal), "`release` warns")
        val bad =
            listOf("http://example.com", "example.com/shop", " https://example.com", "https://") +
                "http://localhost.example.com" +
                "https://example.com/shop?key=1" +
                "https://example.com:abc/shop" +
                "https://example.com:70000" +
                "https://example.com/shop%2"
        for (address in bad) assertFailsWith<GradleException>(address) { checkServer(address) }
    }

    @Test
    fun `a typing mistake in a key stops the build`() {
        PublicKeys.check(listOf(KEY))
        val other = KEY.replace("BGsX", "BGsY")
        for (keys in
            listOf(
                listOf(other),
                listOf(KEY, KEY),
                listOf(""),
                listOf(KEY.dropLast(1)),
            )) assertFailsWith<GradleException>("$keys") {
            PublicKeys.check(keys)
        }
    }

    /** The build in the store has none, so an update signed with the new ones is of no use. */
    @Test
    fun `keys that come after the release are not taken for its own`() {
        keep(emptyList())
        assertEquals("", File(dir, "overdub/1.0/keys").readText())
        val error = assertFailsWith<GradleException> { keep(listOf(KEY)) }
        assertContains(error.message.orEmpty(), "other keys")
    }

    private fun keep(keys: List<String>) {
        val new = File(dir, "new.manifest").apply { writeText("H\thost\n") }
        val list = File(dir, "new.libraries").apply { writeText("") }
        ProjectBuilder.builder().build().tasks.register("keep", KeepRelease::class.java).get().run {
            manifest.set(new)
            libraries.set(list)
            releases.set(File(dir, "overdub"))
            release.set("1.0")
            target.set("desktop")
            publicKeys.set(keys)
            keep()
        }
    }

    private companion object {
        /** The base point of the curve P-256. */
        const val KEY =
            "BGsX0fLhLEJH+Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT+NC4v4af5uO5+tKfA+eFivOM1drMV7Oy7ZAaDe/UfU="
    }
}
