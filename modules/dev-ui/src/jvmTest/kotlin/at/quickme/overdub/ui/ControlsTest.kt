package at.quickme.overdub.ui

import at.quickme.overdub.dev.DevActivity
import at.quickme.overdub.dev.DevPhase.*
import kotlin.test.*

class ControlsTest {
    @Test
    fun `a pending trust prompt cannot be connected before approval`() {
        val state = Controls(DevServers(), null)
        state.review("a".repeat(64), "First")
        assertEquals(Page.Trust, state.page)
        val first = assertNotNull(state.servers.pending)
        state.connect(first)
        assertNull(state.servers.active)
        state.review("b".repeat(64), "Second")
        val second = assertNotNull(state.servers.pending)
        state.approve(first)
        assertEquals(Page.Trust, state.page)
        state.approve(second)
        state.connect(first)
        assertNull(state.servers.active)
        state.connect(second)
        assertEquals(second, state.servers.active)
    }

    @Test
    fun `an app connects at its start only if it asks for that`() {
        val key = "b".repeat(64)
        assertNull(Controls(DevServers(), key).servers.active)
        val state = Controls(DevServers(), key, Start())
        assertEquals(key, state.servers.active?.key)
        assertEquals(CONNECTING, state.activity.phase)
        assertEquals(Page.Closed, state.page)
        // like after a tap on the build computer
        val tapped = Controls(DevServers(), key)
        tapped.open()
        tapped.choose(key, BUILD_COMPUTER)
        assertEquals(tapped.servers.active, state.servers.active)
        assertEquals(tapped.servers.saved, state.servers.saved)
    }

    @Test
    fun `the start connects to nothing but the build computer`() {
        val saved = "${"a".repeat(64)}\tStudio\t"
        for (none in listOf(null, "", "no key")) {
            val without = Controls(DevServers(saved), none, Start())
            assertNull(without.servers.active)
            assertEquals(Page.Closed, without.page)
        }
        val state = Controls(DevServers(saved), "b".repeat(64), Start())
        assertEquals("b".repeat(64), state.servers.active?.key)
        state.review("overdub://dev/${"c".repeat(64)}", "")
        assertEquals(Page.Trust, state.page)
        assertEquals("b".repeat(64), state.servers.active?.key)
    }

    @Test
    fun `a new window, activity or frame in the same process does not connect again`() {
        val start = Start()
        fun frame(servers: DevServers) = Controls(servers, "b".repeat(64), start)
        val servers = DevServers()
        frame(servers).stop()
        assertNull(frame(servers).servers.active)
        assertNull(frame(DevServers()).servers.active)
    }

    @Test
    fun `a live snapshot resumes on the last preview until a new message arrives`() {
        val state = Controls(DevServers(), "b".repeat(64))
        state.review("b".repeat(64), "Laptop")
        state.connect(assertNotNull(state.servers.pending))
        state.receive(DevActivity(APPLIED))
        state.toggleSnapshot()
        assertEquals(PAUSED, state.activity.phase)
        state.toggleSnapshot()
        assertEquals(LIVE, state.activity.phase)
        assertEquals("Laptop", state.detail)
        state.receive(DevActivity(LIVE, reason = "Not shown yet: setup."))
        assertEquals("Not all of it", state.detail)
        state.receive(DevActivity(DISCONNECTED))
        assertEquals("Last preview", state.detail)
        state.receive(DevActivity(BASE_RESTORED))
        state.receive(DevActivity(DISCONNECTED))
        assertEquals("Installed app", state.detail)
        state.stop()
        assertNull(state.servers.active)
    }
}
