package at.quickme.overdub.dev

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class BuildErrorsTest {
    @Test
    fun `it asks once for each failed build`() = runBlocking {
        var answer = "App.kt:3:5 Unresolved reference 'x'."
        FakeHost { answer }
            .use { host ->
                val computer = Computer(host.key)
                try {
                    repeat(3) { assertEquals(answer, computer.errorsOf("failed:1")) }
                    assertEquals(listOf("errors/1\n0"), host.questions.toList())
                    answer = "" // like an older host
                    repeat(3) { assertNull(computer.errorsOf("failed:2")) }
                    assertEquals(2, host.questions.size)
                } finally {
                    computer.close()
                }
            }
    }
}
