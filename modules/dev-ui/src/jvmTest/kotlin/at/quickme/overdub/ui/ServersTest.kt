package at.quickme.overdub.ui

import kotlin.test.*

class ServersTest {
    private val key = "a".repeat(64)

    @Test
    fun `a link never connects by itself and a bad one leaves the active server alone`() {
        val state = DevServers()
        assertTrue(state.review("overdub://dev/$key", "Laptop"))
        assertNull(state.active)
        assertTrue(state.saved.isEmpty())
        state.connect()
        assertEquals(key, state.active?.key)
        assertFalse(state.review("overdub://dev/${key}0", "Other"))
        assertNull(state.pending)
        state.connect()
        assertEquals(key, state.active?.key)
        state.forget(state.saved.single())
        assertEquals(1, state.saved.size)
        state.stop()
        state.forget(state.saved.single())
        assertTrue(state.saved.isEmpty())
    }

    @Test
    fun `a different checkout must be confirmed even with the same label`() {
        val state = DevServers()
        state.review(key, "Studio")
        state.connect()
        state.review("b".repeat(64), "Studio")
        assertEquals(key, state.active?.key)
        state.cancel()
        state.connect()
        assertEquals(key, state.active?.key)
        assertEquals(1, state.saved.size)
    }
}
