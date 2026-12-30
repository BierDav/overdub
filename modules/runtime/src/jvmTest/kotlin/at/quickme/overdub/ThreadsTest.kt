package at.quickme.overdub

import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** App code runs on other threads while an update comes and goes. */
@OptIn(OverdubCompilerApi::class)
class ThreadsTest {
    private object Host : TestHost()

    @AfterTest fun uninstall() = Overdub.uninstall(force = true)

    @Test
    fun aCallThatHasPassedTheCheckRunsAlthoughTheUpdateGoesAway() {
        val update = Overdub.parse(Signed.payload(1), Host)
        val failure = AtomicReference<Throwable>()
        val end = System.nanoTime() + 1_000_000_000
        val callers =
            List(3) {
                thread {
                    try {
                        while (System.nanoTime() < end && failure.get() == null) if (
                            overdubOn && overdubCheck(0)
                        )
                            assertEquals("patched", overdubCall(0))
                    } catch (e: Throwable) {
                        failure.set(e)
                    }
                }
            }
        while (System.nanoTime() < end && failure.get() == null) {
            Overdub.install(update)
            Overdub.uninstall()
        }
        callers.forEach { it.join() }
        assertNull(failure.get(), failure.get()?.stackTraceToString())
    }
}
