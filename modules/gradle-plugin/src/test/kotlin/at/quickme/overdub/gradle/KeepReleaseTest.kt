package at.quickme.overdub.gradle

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import org.gradle.api.GradleException

class KeepReleaseTest {
    @Test
    fun `a build with the hash of nothing is not kept`() {
        val manifest = File(createTempDirectory("overdub-keep").toFile(), "desktop.manifest")
        fun version(plugin: String) = "H\tid\nV\tkotlin 2.5.0\tplugin $plugin\n"
        manifest.writeText(version("fd9ae2be43c645a0"))
        checkPlugin(manifest)
        manifest.writeText(version("e3b0c44298fc1c14"))
        val problem = assertFailsWith<GradleException> { checkPlugin(manifest) }
        assertContains(problem.message.orEmpty(), "every update of it would be refused")
    }
}
