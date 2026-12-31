package at.quickme.overdub.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LaterTest {
    private fun later(vararg notes: String) =
        Later.of("changed 1\n" + notes.joinToString("") { "later: ${it.replace(' ', '\t')}\n" })

    @Test
    fun `it names everything once`() {
        val now =
            later(
                "start setup 1",
                "used title 2",
                "viewModel Model 3",
                "state App 4",
                "a newer line that nobody knows",
            )
        val new = now.since(Later.NOTHING)
        assertEquals(
            ", except setup: build and start the app again" +
                "; if the app has already used title, build and start it again" +
                "; existing objects of Model keep their values" +
                "; what App remembered stays as it is",
            new.text,
        )
        assertEquals(
            "Not shown yet: setup. Build and start the app again.\n" +
                "If the app has already used title, build and start it again.\n" +
                "Existing objects of Model keep their values.\n" +
                "What App remembered stays as it is.",
            new.sentences,
        )
        assertEquals("", now.since(now).text)
        assertEquals("", now.since(now).sentences)
    }

    @Test
    fun `another edit of the same function counts`() {
        val new =
            later("start setup 2", "used title 1").since(later("start setup 1", "used title 1"))
        assertEquals(", except setup: build and start the app again", new.text)
    }

    @Test
    fun `only other routes of a NavHost that was there`() {
        val before = later("routes App 1")
        assertEquals("", before.since(Later.NOTHING).text)
        assertEquals("", later("routes App 1", "routes Other 1").since(before).text)
        assertEquals(
            "; new routes in App, so NavHost shows its start page",
            later("routes App 2").since(before).text,
        )
    }

    @Test
    fun `many names stay short`() {
        val all = Array(9) { "start setup$it 1" }
        assertEquals(
            ", except setup0, setup1, setup2, setup3, ...: build and start the app again",
            later(*all).since(Later.NOTHING).text,
        )
    }

    @Test
    fun `an edit that comes back is not a new one`() {
        val held = later("state App 1")
        assertEquals("; what App remembered stays as it is", held.since(Later.NOTHING).text)
        // Meanwhile App has started anew, or the edit was undone for a while.
        for (between in listOf(later("-state App 1"), later())) {
            assertEquals("", between.since(held).text)
            assertEquals("", held.since(between.after(held)).text)
        }
        assertEquals("", held.since(later("-state App 1").after(Later.NOTHING)).text)
        // But a NavHost starts again with every change.
        val (old, new) = listOf(later("routes App 1"), later("routes App 2"))
        assertTrue("new routes" in old.since(new.after(old)).text)
    }

    @Test
    fun `nothing is old in what goes back to the installed shape`() {
        val anew = Later.of("later: -state\t\t\n")
        val both = later("state App 1", "start setup 1").since(anew.after(Later.NOTHING))
        assertEquals(", except setup: build and start the app again", both.text)
        assertEquals("", later("used setup 1").since(later("start setup 1")).text)
    }
}
