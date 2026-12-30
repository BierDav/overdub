package at.quickme.overdub.cli

import kotlin.test.Test
import kotlin.test.assertEquals

class BuildProgressTest {
    @Test
    fun `predictions follow warm saves and resist a single slow build`() {
        var time = 0L
        val builds = BuildProgress { time }
        fun finish(ms: Long, result: String = "SUCCESSFUL") {
            time += ms
            builds.line("BUILD $result")
            builds.line("Change detected, executing build...")
        }
        builds.begin()
        finish(48000)
        finish(1400)
        finish(2200)
        finish(100, "FAILED")
        time += 430
        assertEquals(
            "ui/2 building:5:prepare 0 430 1800\n",
            builds.header(0).decodeToString(),
        )
        finish(970)
        finish(90000)
        finish(1500)
        assertEquals(1500L, builds.current.value.expected)
        repeat(5) { finish(3500) }
        assertEquals(3500L, builds.current.value.expected)
    }
}
