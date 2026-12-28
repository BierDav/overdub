package at.quickme.overdub.dev

import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.IrohException
import kotlinx.coroutines.awaitCancellation

/** The same for the desktop and for Android, where only the machine code is another one. */
internal actual class Iroh {
    private var endpoint: Endpoint? = null

    actual suspend fun connect(key: String, address: String, protocol: String): Connected = orGone {
        val endpoint = endpoint ?: bind().also { endpoint = it }
        val computer = EndpointAddr(EndpointId.fromString(key), null, listOf(address))
        Connected(endpoint.connect(computer, protocol.encodeToByteArray()))
    }

    private suspend fun bind() =
        try {
            Endpoint.bind(EndpointOptions())
        } catch (e: LinkageError) {
            // for example on a Mac with an Intel processor
            if (!toldAboutLibrary) println("[overdub] no hot reload: no library of iroh here ($e)")
            toldAboutLibrary = true
            awaitCancellation()
        }

    actual fun close() {
        endpoint?.close()
    }
}

/** [Computer] tries again and again. */
@Volatile private var toldAboutLibrary = false

internal actual class Connected(private val connection: Connection) {
    actual suspend fun ask(question: ByteArray): Reply = orGone {
        val stream = connection.openBi()
        stream.send().run {
            writeAll(question)
            finish()
        }
        Reply(stream)
    }

    actual fun close() =
        try {
            connection.close(0, ByteArray(0))
        } catch (_: IrohException) {
            // it is closed already
        }
}

internal actual class Reply(private val stream: BiStream) {
    actual suspend fun read(): ByteArray = orGone { stream.recv().read(PIECE) }

    private companion object {
        const val PIECE = 65_536u
    }
}

private inline fun <T> orGone(action: () -> T): T =
    try {
        action()
    } catch (e: IrohException) {
        throw Gone(e.message(), e)
    }
