package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.patch.OtherPlugin
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** What two versions of the plugin say about the same source, see ADR 0024. */
class OtherPluginTest {
    private val release = listOf("H\tapp", "F\t0\told1\tone", "F\t1\told2\ttwo", "F\t2\told3\tgone")

    @Test
    fun `only what the plugin of the release calls unchanged gets the hash of this one`() {
        val both =
            OtherPlugin(
                release,
                listOf("H\tx", "F\t0\told1\tone", "F\t1\tedited\ttwo"),
                listOf("H\ty", "F\t5\tnew1\tone", "F\t6\tnew2\ttwo"),
            )
        assertEquals(emptyList(), both.problems)
        assertEquals(
            listOf("H\tapp", "F\t0\tnew1\tone", "F\t1\tchanged old2\ttwo", "F\t2\told3\tgone"),
            both.lines(),
        )
    }

    private fun problem(before: List<String>, now: List<String>, more: String = "H\tapp") =
        OtherPlugin(release + more, before, now).problems.joinToString()

    @Test
    fun `two versions that see the source differently refuse the update`() {
        val one = "F\t0\ta\tone"
        assertContains(
            problem(listOf(one), listOf("F\t0\ta\tother")),
            "only one of them knows 'F one'",
        )
        assertContains(problem(listOf(one, one), listOf(one)), "'F one' is there twice")
        val property = "P\tInt var\tname"
        assertContains(
            problem(listOf(property), listOf("P\tInt val\tname")),
            "they do not agree about 'P name'",
        )
        // a kind of line that only the release has, for code that is gone
        assertContains(
            problem(listOf(one), listOf(one), more = "Q\tsomething"),
            "does not know what 'Q' in the release is",
        )
        assertContains(
            problem(listOf(one), listOf(one), more = "j\tNEW\tsomething"),
            "does not know what 'j NEW' in the release is",
        )
    }
}
