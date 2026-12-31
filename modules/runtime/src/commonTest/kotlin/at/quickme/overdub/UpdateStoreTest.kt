package at.quickme.overdub

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val crash = IllegalStateException("a secret")

/** Every [UpdateStore] is one start of the app, all with the same files. */
class UpdateStoreTest {
    private val path = "build/tmp/updates/${Random.nextLong().toULong()}"
    private val folder = Folder(path)

    @AfterTest
    fun clean() {
        folder.keepOnly(emptySet())
        Overdub.uninstall(force = true)
    }

    private fun start(withUi: Boolean = true, host: OverdubHost = TestHost()): UpdateStore {
        Overdub.uninstall(force = true)
        return UpdateStore(folder, Signed.KEY, host).also { it.start(withUi) }
    }

    /** A start in which the UI appears and nothing happens. */
    private fun goodRun() = start().also { it.worked() }

    /** The number of the update that runs, null for the shipped app. */
    private val running
        get() = Overdub.active?.label?.substringAfterLast('.')?.toInt()

    private fun files() = folder.names().toSet() - Processes.FILE

    private fun assertRuns(number: Int?) = assertEquals(number, running)

    /** The app has worked with these updates, one after the other. */
    private fun history(vararg numbers: Int) {
        for (number in numbers) {
            assertTrue(goodRun().accept(Signed.update(number)))
            goodRun()
            assertRuns(number)
        }
    }

    @Test
    fun anUpdateIsUsedFromTheNextStartOn() {
        val first = start()
        assertRuns(null)
        assertEquals(emptyList(), folder.names(), "an app without updates writes nothing")
        assertTrue(first.accept(Signed.update(1)))
        assertRuns(null)
        repeat(5) {
            val next = goodRun()
            assertRuns(1)
            assertNull(next.problem)
        }
    }

    @Test
    fun oneCrashIsEnoughForAnUpdateThatNeverWorked() {
        start().accept(Signed.update(1))
        start().crashed(crash)
        assertRuns(1)
        val next = start()
        assertRuns(null)
        assertContains(next.problem.orEmpty(), "went back from update 1")
    }

    @Test
    fun theAppGoesBackToTheLastUpdateThatWorked() {
        history(1, 2)
        start().accept(Signed.update(3))
        start().crashed(crash)
        assertRuns(3)
        goodRun()
        assertRuns(2)
        // the one that crashed takes the place of nothing
        start().accept(Signed.update(4))
        start().crashed(crash)
        goodRun()
        assertRuns(2)
    }

    @Test
    fun aRepairReplacesAnUpdateThatCrashes() {
        history(1)
        start().accept(Signed.update(2))
        val crashing = start()
        assertRuns(2)
        assertTrue(crashing.accept(Signed.update(3)))
        crashing.crashed(crash)
        start()
        assertRuns(3)
        start()
        start()
        assertRuns(1)
    }

    @Test
    fun anUpdateOnTrialIsNoVersionToGoBackTo() {
        history(1)
        start().accept(Signed.update(2))
        start().accept(Signed.update(3))
        start().crashed(crash)
        assertRuns(3)
        start()
        assertRuns(1)
    }

    @Test
    fun anAppThatIsAboutToEndDoesNotWork() {
        start().accept(Signed.update(1))
        // the UI thread goes on while a crash reporter sends the exception
        start().run {
            crashed(crash)
            worked()
        }
        start()
        assertRuns(if (UNCAUGHT_ENDS_APP) null else 1)
    }

    @Test
    fun aHangOrACrashOutsideOfKotlinNeedsTwoStarts() {
        start().accept(Signed.update(1))
        start()
        assertRuns(1)
        start()
        assertRuns(1)
        start()
        assertRuns(null)
    }

    @Test
    fun anUpdateThatHasWorkedIsGoneAfterThreeBadRunsInARow() {
        history(1, 2)
        repeat(2) { start() }
        goodRun()
        repeat(2) { start().crashed(crash) }
        goodRun()
        assertRuns(2)
        repeat(3) {
            start()
            assertRuns(2)
        }
        start()
        assertRuns(1)
    }

    @Test
    fun crashesLongAfterTheStartCountOnPhones() {
        history(1)
        repeat(3) {
            goodRun().crashed(crash)
            assertRuns(1)
        }
        start()
        // on the desktop, the app may go on without the thread that crashed
        assertRuns(if (UNCAUGHT_ENDS_APP) null else 1)
    }

    @Test
    fun anUpdateThatCrashedIsNeverTakenAgain() {
        history(1)
        start().accept(Signed.update(2))
        start().crashed(crash)
        val next = start()
        assertFalse(next.accept(Signed.update(2)))
        start()
        assertRuns(1)
        assertTrue(start().accept(Signed.update(3)))
    }

    @Test
    fun nobodyCanOfferAnOldUpdateAgain() {
        val first = start()
        assertTrue(first.accept(Signed.update(3)))
        assertFalse(first.accept(Signed.update(2)), "older than the one that waits")
        assertFalse(first.accept(Signed.update(3)))
        assertTrue(first.accept(Signed.update(4)))
        val next = goodRun()
        assertRuns(4)
        for (old in 1..4) assertFalse(next.accept(Signed.update(old)))
        goodRun()
        assertRuns(4)
    }

    @Test
    fun aWithdrawnUpdateLeadsToTheShippedApp() {
        history(1, 2)
        assertTrue(start().accept(Signed.update(Signed.NOTHING)))
        val next = goodRun()
        assertRuns(null)
        assertNull(next.problem)
        assertFalse(next.accept(Signed.update(2)))
        goodRun()
        assertRuns(null)
    }

    @Test
    fun whatIsNotSignedIsRefused() {
        val first = start()
        assertFalse(first.accept(Signed.payload(1)))
        assertContains(first.problem.orEmpty(), "not signed")
        assertFalse(first.accept("<html>Welcome to our hotel".encodeToByteArray()))
        assertFalse(first.accept(ByteArray(0)))
        start()
        assertRuns(null)
    }

    @Test
    fun aNewVersionOfTheAppForgetsTheUpdatesOfTheOldOne() {
        history(1, 2)
        start().accept(Signed.update(3))
        start(host = TestHost("new"))
        assertRuns(null)
        assertEquals(emptySet(), files())
    }

    @Test
    fun aDamagedUpdateIsReplacedAndMayComeAgain() {
        history(1, 2)
        folder.write("2.ovd", Signed.update(2).copyOf(50))
        val next = goodRun()
        assertRuns(1)
        assertContains(next.problem.orEmpty(), "update 2 is lost")
        assertTrue(next.accept(Signed.update(2)))
        goodRun()
        assertRuns(2)
    }

    @Test
    fun aDamagedUpdateDoesNotBringBackOneThatCrashed() {
        history(1)
        start().accept(Signed.update(2))
        start().crashed(crash)
        folder.delete("1.ovd")
        val next = start()
        assertRuns(null)
        assertFalse(next.accept(Signed.update(2)))
    }

    @Test
    fun aDamagedMemoryLeadsToTheShippedApp() {
        for (damage in listOf("", "1 host 2 2 worked", "something else entirely")) {
            history(1, 2)
            folder.write("memory", damage.encodeToByteArray())
            val next = start()
            assertRuns(null)
            assertEquals(emptySet(), files())
            assertTrue(next.accept(Signed.update(1)), "the updates can come again")
            folder.keepOnly(emptySet())
        }
    }

    @Test
    fun aStartInTheBackgroundDoesNotCount() {
        start(withUi = false).accept(Signed.update(1))
        repeat(5) { start(withUi = false) }
        assertRuns(1)
        // but an exception is one, with or without a UI
        start(withUi = false).crashed(crash)
        start(withUi = false)
        assertRuns(null)
    }

    @Test
    fun aStartInTheBackgroundCountsOnceItShowsAUi() {
        start().accept(Signed.update(1))
        repeat(2) {
            start(withUi = false).run {
                opened()
                opened()
            }
            assertRuns(1)
        }
        start(withUi = false)
        assertRuns(null)
    }

    @Test
    fun aUiThatStartsDuringACrashDoesNotHideIt() {
        start().accept(Signed.update(1))
        start(withUi = false).run {
            crashed(crash)
            opened()
        }
        start()
        assertRuns(null)
    }

    @Test
    fun anotherWindowOfTheAppIsNoNewStart() {
        history(1)
        repeat(4) {
            start(withUi = false).run {
                opened()
                worked()
                opened()
            }
            assertRuns(1)
        }
    }

    @Test
    fun onlyFilesThatAreNeededStay() {
        history(1, 2, 3)
        assertEquals(setOf("2.ovd", "3.ovd", "memory"), files())
        assertTrue(start().accept(Signed.update(4)))
        start().crashed(crash)
        start()
        // the last two are for a deployment server
        assertEquals(setOf("3.ovd", "memory", "failed", "crash"), files())
    }

    @Test
    fun workedSaysNothingAboutAnUpdateThatDoesNotRun() {
        val first = start()
        first.accept(Signed.update(1))
        first.worked()
        start().crashed(crash)
        start()
        assertRuns(null)
    }
}
