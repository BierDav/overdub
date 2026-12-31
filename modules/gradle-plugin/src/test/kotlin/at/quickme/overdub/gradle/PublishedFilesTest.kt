package at.quickme.overdub.gradle

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathFactory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import org.junit.jupiter.api.Tag

/**
 * What Maven Central refuses would only show up when a version is released, see
 * https://central.sonatype.org/publish/requirements/. CI signs with a key that it throws away.
 */
@Tag("apple-modules")
class PublishedFilesTest {
    private val repository = File(System.getProperty("overdub.repository"))
    private val poms = repository.walk().filter { it.extension == "pom" }.toList()

    @Test
    fun `everything that an app needs is there`() {
        val names = poms.map { it.parentFile.parentFile.name }
        for (name in
            listOf(
                "at.quickme.overdub.gradle.plugin",
                "at.quickme.overdub.apk.gradle.plugin",
                "overdub-apk",
                "overdub-compiler",
                "overdub-compiler-kotlin24",
                "overdub-dev",
                "overdub-dev-jvm",
                "overdub-dev-ui",
                "overdub-dev-ui-jvm",
                "overdub-gradle-plugin",
                "overdub-runtime",
                "overdub-runtime-jvm",
                "overdub-scene",
            )) assertContains(names, name)
    }

    /** The controls support it, but an app without it must not get it. */
    @Test
    fun `nothing depends on Nucleus`() {
        val metadata = repository.walk().filter { it.extension in setOf("pom", "module") }
        assertEquals(emptyList(), metadata.filter { "nucleus" in it.readText() }.toList())
    }

    @Test
    fun `Maven Central takes every module`() {
        assertEquals(emptyList(), poms.flatMap(::problems))
    }

    @Test
    fun `every file is signed if there is a key`() {
        if (System.getenv("SIGNING_KEY").isNullOrEmpty()) return
        val files =
            poms.flatMap { it.parentFile.listFiles().orEmpty().toList() }.map { it.path }.toSet()
        // Central gets no lists of versions, and snapshots have one in here.
        val toSign = files.filter {
            File(it).extension !in setOf("asc", "md5", "sha1", "sha256", "sha512") &&
                File(it).name != "maven-metadata.xml"
        }
        assertEquals(emptyList(), toSign.filter { "$it.asc" !in files })
    }

    /** Others download it by this name and expect this folder in it. */
    @Test
    fun `the command line tool starts from its archive`() {
        val app = TestApp()
        val name = "overdub-cli-${app.version}"
        val archive = File(System.getProperty("overdub.release"), "$name.zip")
        assertEquals("", app.output("unzip", "-q", archive.path))
        assertContains(app.output("$name/bin/overdub", "--help"), "Usage: overdub")
        app.delete()
    }

    private fun problems(pom: File): List<String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pom)
        val xpath = XPathFactory.newInstance().newXPath()
        fun text(path: String) = xpath.evaluate("/project/$path", document).trim()

        val packaging = text("packaging").ifEmpty { "jar" }
        val files =
            if (packaging == "pom") emptyList()
            else listOf(".$packaging", "-sources.jar", "-javadoc.jar")
        return REQUIRED.filter { text(it).isEmpty() }.map { "${pom.name} has no $it" } +
            files
                .filterNot { File(pom.parentFile, pom.nameWithoutExtension + it).exists() }
                .map { "${pom.name} has no file $it" }
    }

    private companion object {
        val REQUIRED =
            listOf(
                "groupId",
                "artifactId",
                "version",
                "name",
                "description",
                "url",
                "licenses/license/name",
                "licenses/license/url",
                "developers/developer/name",
                "developers/developer/url",
                "scm/connection",
                "scm/developerConnection",
                "scm/url",
            )
    }
}
