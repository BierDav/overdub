package at.quickme.overdub.dev

import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import computer.iroh.SecretKey
import computer.iroh.presetMinimal
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class BuildErrorsTest {
    @Test
    fun `it asks once for each failed build`() = runBlocking {
        val secret = SecretKey.generate()
        val key = secret.public().toString()
        val questions = CopyOnWriteArrayList<String>()
        var answer = "App.kt:3:5 Unresolved reference 'x'."
        val host =
            Endpoint.bind(
                EndpointOptions(
                    preset = presetMinimal(),
                    bindAddr = "127.0.0.1:${portOf(key)}",
                    secretKey = secret.toBytes(),
                    alpns = listOf(PROTOCOL.encodeToByteArray()),
                    relayMode = RelayMode.disabled(),
                )
            )
        val serving =
            launch(Dispatchers.IO) {
                val app = host.acceptNext()!!.accept().connect()
                while (true) {
                    val stream = app.acceptBi()
                    questions += stream.recv().readToEnd(1000u).decodeToString()
                    stream.send().writeAll(answer.encodeToByteArray())
                    stream.send().finish()
                }
            }
        val computer = Computer(key)
        try {
            repeat(3) { assertEquals(answer, computer.errorsOf("failed:1")) }
            assertEquals(listOf("errors/1\n0"), questions.toList())
            answer = "" // like an older host
            repeat(3) { assertNull(computer.errorsOf("failed:2")) }
            assertEquals(2, questions.size)
        } finally {
            serving.cancel()
            computer.close()
            host.close()
        }
    }
}
