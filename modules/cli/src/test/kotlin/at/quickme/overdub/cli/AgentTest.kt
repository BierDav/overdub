package at.quickme.overdub.cli

import com.github.ajalt.clikt.testing.test
import kotlin.test.*

class AgentTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-agent").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    @Test
    fun `agent without a host fails closed in JSON`() {
        val result = overdub().test(listOf("agent", "--project", dir.path, "list", "--json"))
        assertContains(result.output, "\"error\":\"offline\"")
        assertNotEquals(0, result.statusCode)
    }
}
