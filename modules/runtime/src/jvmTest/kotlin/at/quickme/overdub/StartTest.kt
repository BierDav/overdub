package at.quickme.overdub

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Builds for development often have no keys, or no Overdub at all. */
class StartTest {
    private val directory = kotlin.io.path.createTempDirectory("overdub-start").toFile()
    private val events = Events()

    private fun start(keys: List<String>, host: OverdubHost = TestHost()) =
        Updates.start(host, directory.path, keys, server = null, onEvent = events)

    @Test
    fun `a build without keys or without Overdub starts, but takes no updates`() {
        for (none in listOf(emptyList(), listOf(""))) {
            events.all.clear()
            start(none)
            assertContains(events.problem.orEmpty(), "no publicKeys")
        }
        assertFailsWith<IllegalArgumentException>("the backup key is missing") {
            start(listOf(Signed.KEY, ""))
        }
        start(listOf(Signed.KEY), TestHost(""))
        assertContains(events.problem.orEmpty(), "without Overdub")
        assertEquals(null, Updates.running)
        assertEquals(UpdateEvent.Kind.WARNING, Updates.checkBlocking().kind)
        assertEquals(UpdateEvent.Kind.WARNING, Updates.accept(Signed.update(1)).kind)
        assertEquals(emptyList(), directory.list().orEmpty().toList())
    }
}
