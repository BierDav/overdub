package at.quickme.overdub.cli

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * The computer's end of the cables to Android devices. `adb reverse` only takes TCP, but iroh
 * speaks UDP: so every connection carries datagrams for the [port] of the [DevServer], each behind
 * its length. `Cable` in `overdub-dev` is the other end.
 */
internal class Cables(private val port: Int) {
    private val server = ServerSocket(port, 0, LOCAL)

    fun start() {
        thread(isDaemon = true, name = "cables") {
            while (!server.isClosed) {
                val device =
                    try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                thread(isDaemon = true, name = "cable") { carry(device) }
            }
        }
    }

    fun stop() = server.close()

    private fun carry(device: Socket) {
        // Its port tells the devices apart.
        DatagramSocket(0, LOCAL).use { datagrams ->
            datagrams.connect(LOCAL, port)
            try {
                device.use {
                    it.tcpNoDelay = true
                    // Without it, the device could not know that somebody listens here.
                    it.getOutputStream().write(ByteArray(2))
                    thread(isDaemon = true, name = "to the cable") { answers(datagrams, it) }
                    val input = DataInputStream(it.getInputStream().buffered())
                    val data = ByteArray(LARGEST)
                    while (true) {
                        val size = input.readUnsignedShort()
                        input.readFully(data, 0, size)
                        datagrams.send(DatagramPacket(data, size))
                    }
                }
            } catch (_: IOException) {
                // the cable is out
            }
        }
    }

    private fun answers(datagrams: DatagramSocket, device: Socket) {
        val packet = DatagramPacket(ByteArray(LARGEST), LARGEST)
        try {
            while (true) {
                packet.length = LARGEST
                datagrams.receive(packet)
                // in one piece, so that TCP does not send the length on its own
                val frame = ByteArray(2 + packet.length)
                frame[0] = (packet.length shr Byte.SIZE_BITS).toByte()
                frame[1] = packet.length.toByte()
                packet.data.copyInto(frame, 2, 0, packet.length)
                device.getOutputStream().write(frame)
            }
        } catch (_: IOException) {
            // the cable is out
        }
    }

    private companion object {
        val LOCAL: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        const val LARGEST = 65_535
    }
}
