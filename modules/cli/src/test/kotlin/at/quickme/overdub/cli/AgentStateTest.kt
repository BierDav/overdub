package at.quickme.overdub.cli

import kotlin.test.*
import kotlinx.serialization.json.*

class AgentStateTest {
    @Test
    fun `a consumed pair code never admits a second process and revocation survives reconnect`() {
        val dir = kotlin.io.path.createTempDirectory("overdub-pair").toFile()
        try {
            val phones = Phones(Revisions("key", emptyList(), dir))
            val code = phones.pair().need("code")
            val hello =
                obj(
                    "token" to uid(),
                    "code" to code,
                    "build" to "test",
                    "platform" to "android",
                    "root" to "main",
                    "queries" to strings(emptyList()),
                )
            assertFailsWith<AgentFailure> { phones.exchange(hello.plusFields("code" to uid())) }
            phones.exchange(hello)
            phones.exchange(hello)
            assertFailsWith<AgentFailure> { phones.exchange(hello.plusFields("token" to uid())) }
            val session = phones.list().single().need("session")
            val report =
                obj(
                    "token" to hello.need("token"),
                    "lifecycle" to "hidden",
                    "installed" to "rev2",
                    "rendered" to "rev1",
                    "offered" to "rev2",
                    "events" to
                        JsonArray(
                            listOf(obj("n" to 4, "type" to "installed", "revision" to "rev2"))
                        ),
                )
            repeat(2) { phones.exchange(report) }
            val events = phones.events(session).after(obj())["events"]!!.jsonArray
            assertEquals(listOf("gap", "installed"), events.map { it.jsonObject.str("type") })
            val wait =
                phones.command(
                    session,
                    "wait",
                    obj("revision" to "rev2", "phase" to "rendered", "timeout" to 5),
                )
            assertEquals("timeout", wait.str("error"))
            assertEquals("rev1", wait.str("rendered"))
            phones.command(session, "revoke", obj())
            assertFailsWith<AgentFailure> { phones.exchange(hello) }
            assertFailsWith<AgentFailure> { phones.exchange(report) }
            assertTrue(phones.list().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `leases fence expired writers and evicted request outcomes never repeat`() {
        var clock = 0L
        val control = Control("alice") { clock }
        val request = obj("op" to "press", "requestId" to "one", "lease" to "alice")
        var count = 0
        fun dispatch(r: JsonObject) = control.run(r) { obj("count" to ++count) }
        repeat(2) { assertEquals("1", dispatch(request).str("count")) }
        repeat(40) { dispatch(request.plusFields("requestId" to uid())) }
        assertEquals("unknown_outcome", dispatch(request).str("error"))
        clock += control.remaining()
        assertFailsWith<AgentFailure> { dispatch(request.plusFields("requestId" to "late")) }
        val claim = obj("op" to "claim", "lease" to "bob")
        assertTrue("leaseMs" in dispatch(claim))
        assertFailsWith<AgentFailure> { dispatch(request) }
        assertEquals(41, count)
    }

    @Test
    fun `eviction and a reset cursor are visible to readers`() {
        val stream = Events()
        repeat(300) { stream.add("frame") }
        val lost = stream.after(obj("after" to 1))
        assertEquals("true", lost.str("gap"))
        assertEquals(256, lost["events"]!!.jsonArray.size)
        assertEquals("true", stream.after(obj("after" to 301)).str("gap"))
        val tail = stream.after(obj("after" to 299))
        assertEquals("false", tail.str("gap"))
        assertEquals("300", tail.str("cursor"))
        assertEquals(1, tail["events"]!!.jsonArray.size)
    }
}
