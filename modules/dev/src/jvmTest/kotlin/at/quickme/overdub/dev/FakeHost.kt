package at.quickme.overdub.dev

import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.IrohException
import computer.iroh.RelayMode
import computer.iroh.SecretKey
import computer.iroh.presetMinimal
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Stands for `overdub dev`. [answer] is null if the connection ends instead. */
internal class FakeHost(private val answer: (String) -> String?) : AutoCloseable {
    private val secret = SecretKey.generate()
    val key = secret.public().toString()
    val questions = CopyOnWriteArrayList<String>()
    private val scope = CoroutineScope(Dispatchers.IO)
    private val host = runBlocking {
        Endpoint.bind(
            EndpointOptions(
                preset = presetMinimal(),
                bindAddr = "127.0.0.1:${portOf(key)}",
                secretKey = secret.toBytes(),
                alpns = listOf(PROTOCOL.encodeToByteArray()),
                relayMode = RelayMode.disabled(),
            )
        )
    }

    init {
        scope.launch {
            while (true) {
                val app = host.acceptNext()!!.accept().connect()
                try {
                    while (true) {
                        val stream = app.acceptBi()
                        val question = stream.recv().readToEnd(1000u).decodeToString()
                        questions += question
                        val answer = answer(question)
                        if (answer == null) {
                            app.close(0L, ByteArray(0))
                            break
                        }
                        stream.send().writeAll(answer.encodeToByteArray())
                        stream.send().finish()
                    }
                } catch (_: IrohException) {
                    // the app is gone
                }
            }
        }
    }

    override fun close() {
        scope.cancel()
        host.close()
    }
}
