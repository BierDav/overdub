package at.quickme.overdub.dev

import kotlin.test.*
import kotlinx.coroutines.runBlocking

class DevTransferTest {
    @Test
    fun `timing metadata is removed even across packet boundaries`() = runBlocking {
        val transfer = DevTransfer {}
        val bytes = "ui/2 building:4:compile 4 1000 2800\nedit".encodeToByteArray()
        bytes.forEach { transfer.read(byteArrayOf(it)) }
        assertEquals("edit", transfer.payload(bytes)?.decodeToString())
        assertEquals("building:4:compile", transfer.state)
        assertEquals(DevBuild(4, BuildStage.COMPILE, 1000, 2800), transfer.build)
    }

    @Test
    fun `a split progress header reports only payload bytes and rejects a cut transfer`() =
        runBlocking {
            val events = mutableListOf<DevActivity>()
            val transfer = DevTransfer { events.add(it) }
            val header = "ui/2 idle 4 0 0\n"
            for (byte in header.encodeToByteArray()) transfer.read(byteArrayOf(byte))
            transfer.read("ab".encodeToByteArray())
            assertEquals(.5f, events.lastOrNull()?.fraction)
            assertNull(transfer.payload((header + "ab").encodeToByteArray()))
            transfer.read("cd".encodeToByteArray())
            assertEquals(1f, events.last().fraction)
            assertEquals(
                "abcd",
                transfer.payload((header + "abcd").encodeToByteArray())?.decodeToString(),
            )
            transfer.begin()
            assertEquals("idle", transfer.state)
            val old = "!requires-new-build".encodeToByteArray()
            transfer.read(old)
            assertContentEquals(old, transfer.payload(old))
            assertEquals("-", transfer.state)
            transfer.begin()
            val cut = "ui/2 failed".encodeToByteArray()
            transfer.read(cut)
            assertNull(transfer.payload(cut))
        }
}
