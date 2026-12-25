package at.quickme.overdub.dev

import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CableTest {
    private val local = InetAddress.getByName("127.0.0.1")

    @Test
    fun `it carries datagrams, also after somebody has pulled it out`() {
        val changes = LinkedBlockingQueue<Unit>()
        val computer = ServerSocket(0, 0, local).apply { soTimeout = 5000 }
        val cable = Cable(computer.localPort) { changes += Unit }
        val iroh = DatagramSocket(0, local).apply { soTimeout = 5000 }
        val port = cable.address.substringAfter(':').toInt()
        val hello = "hello".encodeToByteArray()
        repeat(2) {
            computer.accept().use { device ->
                device.getOutputStream().write(byteArrayOf(0, 0))
                assertNotNull(changes.poll(5, TimeUnit.SECONDS), "it is in")
                iroh.send(DatagramPacket(hello, hello.size, local, port))
                val input = DataInputStream(device.getInputStream())
                assertEquals(5, input.readUnsignedShort())
                assertEquals("hello", String(ByteArray(5).also(input::readFully)))
                device.getOutputStream().write(byteArrayOf(0, 2) + "ok".encodeToByteArray())
                val answer = DatagramPacket(ByteArray(10), 10).also(iroh::receive)
                assertEquals("ok", String(answer.data, 0, answer.length))
            }
            assertNotNull(changes.poll(5, TimeUnit.SECONDS), "it is out")
        }
        // adb does this if nobody listens on the computer
        computer.accept().close()
        assertNull(changes.poll(300, TimeUnit.MILLISECONDS))
        cable.close()
        computer.close()
        iroh.close()
    }

    @Test
    fun `it lets go of a computer that never answers`() {
        ServerSocket(0, 0, local).use { computer ->
            computer.soTimeout = 5000
            val cable = Cable(computer.localPort) {}
            computer.accept().use { device ->
                device.soTimeout = 5000
                cable.close()
                assertEquals(-1, device.getInputStream().read())
            }
        }
    }

    @Test
    fun `the port only depends on the key`() {
        // The same as in the test of `DevKey` in the command line tool.
        assertEquals(20_000 + (0xb12b6f2dL % 10_000).toInt(), portOf("b12b6f2dd0c8751c"))
    }

    @Test
    fun `an address is not a key`() {
        assertTrue(isKey("b12b6f2dd0c8751c".repeat(4)))
        assertFalse(isKey("http://127.0.0.1:4280"))
    }
}
