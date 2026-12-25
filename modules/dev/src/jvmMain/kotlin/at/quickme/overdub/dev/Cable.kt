package at.quickme.overdub.dev

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import kotlin.concurrent.thread

/**
 * The cable. `adb reverse` leads a TCP port of the device to the computer, but iroh speaks UDP. So
 * this offers a UDP port on the device, and sends every datagram behind its length through the TCP
 * connection. `Cables` in the command line tool is the other end.
 */
internal class Cable(port: Int, private val onChange: () -> Unit) {
    private val computer = InetSocketAddress(LOCAL, port)
    private val datagrams = DatagramSocket(0, LOCAL)

    /** Where iroh in this app sends from. */
    @Volatile private var iroh: SocketAddress? = null

    /** The one that may become the [cable], as soon as the computer answers. */
    @Volatile private var socket: Socket? = null
    @Volatile private var cable: Socket? = null
    @Volatile private var closed = false

    val address = "127.0.0.1:${datagrams.localPort}"

    init {
        thread(isDaemon = true, name = "overdub to the cable") { send() }
        thread(isDaemon = true, name = "overdub from the cable") {
            while (!closed) {
                receive()
                Thread.sleep(RETRY)
            }
        }
    }

    /** Without a cable a datagram is lost, like in every network. */
    private fun send() {
        val packet = DatagramPacket(ByteArray(LARGEST), LARGEST)
        while (!closed) {
            try {
                packet.length = LARGEST
                datagrams.receive(packet)
                iroh = packet.socketAddress
                val out = cable?.getOutputStream() ?: continue
                // in one piece, so that TCP does not send the length on its own
                val frame = ByteArray(2 + packet.length)
                frame[0] = (packet.length shr Byte.SIZE_BITS).toByte()
                frame[1] = packet.length.toByte()
                packet.data.copyInto(frame, 2, 0, packet.length)
                out.write(frame)
            } catch (_: IOException) {
                // `receive` notices it, too
            }
        }
    }

    private fun receive() {
        try {
            Socket().use { socket ->
                this.socket = socket
                if (closed) return
                socket.tcpNoDelay = true
                socket.connect(computer, CONNECT)
                val input = DataInputStream(socket.getInputStream().buffered())
                // adb accepts a connection even if nobody listens on the computer
                if (input.readUnsignedShort() != 0) return
                cable = socket
                onChange()
                val data = ByteArray(LARGEST)
                while (true) {
                    val size = input.readUnsignedShort()
                    input.readFully(data, 0, size)
                    iroh?.let { datagrams.send(DatagramPacket(data, size, it)) }
                }
            }
        } catch (_: IOException) {
            // no cable, or not any more
        }
        if (cable != null) {
            cable = null
            onChange()
        }
    }

    fun close() {
        closed = true
        datagrams.close()
        socket?.close()
    }

    private companion object {
        val LOCAL: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        const val LARGEST = 65_535
        const val CONNECT = 1_000
        const val RETRY = 1_000L
    }
}
