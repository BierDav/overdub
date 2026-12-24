package at.quickme.overdub.gradle

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathFactory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * What Maven Central refuses would only show up when a version is released, see
 * https://central.sonatype.org/publish/requirements/. The signatures are missing here.
 */
class PublishedFilesTest {
    private val repository = File(System.getProperty("overdub.repository"))
    private val poms = repository.walk().filter { it.extension == "pom" }.toList()

    @Test
    fun `everything that an app needs is there`() {
        val names = poms.map { it.parentFile.parentFile.name }
        for (name in
            listOf(
                "at.quickme.overdub.gradle.plugin",
                "overdub-compiler",
                "overdub-dev",
                "overdub-dev-jvm",
                "overdub-gradle-plugin",
                "overdub-runtime",
                "overdub-runtime-jvm",
            )) assertContains(names, name)
    }

    @Test
    fun `Maven Central takes every module`() {
        assertEquals(emptyList(), poms.flatMap(::problems))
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
