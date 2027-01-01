package at.quickme.overdub

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An app with a key for every day and one from the safe. */
class TrustedKeysTest {
    private val directory = kotlin.io.path.createTempDirectory("overdub-keys").toFile()
    private val events = Events()
    private val daily = newKey()
    private val backup = newKey()
    private val stranger = newKey()

    @AfterTest
    fun clean() {
        directory.deleteRecursively()
        Overdub.uninstall(force = true)
    }

    private fun newKey() =
        KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()

    private fun pointOf(key: KeyPair) =
        Base64.getEncoder().encodeToString(key.public.encoded.takeLast(65).toByteArray())

    private fun start(vararg trusted: KeyPair = arrayOf(daily, backup)): UpdateStore {
        Overdub.uninstall(force = true)
        events.all.clear()
        val keys = TrustedKeys(trusted.map(::pointOf))
        return UpdateStore(Folder(directory.path), keys, TestHost(), events).also { it.start() }
    }

    /** The label of the update is `1.4.<payload>`. */
    private fun update(key: KeyPair, number: Long, payload: Int): ByteArray {
        val content = Signed.payload(payload)
        val signature =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key.private)
                update(SignedUpdate.signedPart(number, content))
                sign()
            }
        return SignedUpdate(signature, number, content).toByteArray()
    }

    private fun assertRuns(label: String?) = assertEquals(label, Overdub.active?.label)

    @Test
    fun `both keys work, and no other`() {
        assertFalse(start().takes(update(stranger, 9, payload = 1)))
        assertContains(events.problem.orEmpty(), "not signed with a key of this app")
        assertTrue(start().takes(update(daily, 1, payload = 1)))
        start().confirm()
        assertRuns("1.4.1")
        assertTrue(start().takes(update(backup, 2, payload = 2)))
        val app = start()
        assertRuns("1.4.2")
        assertEquals(
            2,
            app.runningNumber,
            "the number of the publication, without the place of the key",
        )
    }

    /** The thief takes the highest number there is, so that no repair could follow. */
    @Test
    fun `the backup key ends a stolen one`() {
        assertTrue(start().takes(update(daily, SignedUpdate.BACK - 1, payload = 1)))
        start().confirm()
        assertRuns("1.4.1")
        assertFalse(
            start().takes(update(daily, 5, payload = 3)),
            "the owner has lost with this key",
        )
        assertTrue(start().takes(update(backup, 5, payload = 2)))
        start().confirm()
        assertRuns("1.4.2")
        assertFalse(start().takes(update(daily, SignedUpdate.BACK - 1, payload = 1)))
        assertTrue(start().takes(update(backup, 6, payload = 3)))
    }

    /** Otherwise nobody hears that somebody has the stolen key and a way to the apps. */
    @Test
    fun `an update of an ended key is refused and not only old`() {
        fun assertRefused(app: UpdateStore, number: Long, payload: Int = 1) {
            val event = app.accept(update(daily, number, payload))
            assertEquals(UpdateEvent.Kind.REFUSED, event.kind, event.message)
            assertEquals(number, event.update)
            assertContains(event.message, "a later key has ended the one that signed it")
            assertContains(events.all, event)
        }
        val first = start()
        assertTrue(first.takes(update(daily, 1, payload = 1)))
        assertTrue(first.takes(update(backup, 2, payload = 2)))
        assertRefused(first, 9)
        assertRefused(start(), 9)
        assertRuns("1.4.2")
        // also what would only take something back, and after a repair that did not work
        assertRefused(start(), 10, payload = Signed.NOTHING)
        start().crashed(IllegalStateException())
        assertRefused(start(), 11)
        assertRuns(null)
        val old = start().accept(update(backup, 1, payload = 3))
        assertEquals(UpdateEvent.Kind.UP_TO_DATE, old.kind, "the key is good, this one is only old")
    }

    @Test
    fun `a repair that crashes does not bring back what the stolen key has signed`() {
        start().takes(update(daily, 7, payload = 1))
        start().confirm()
        start().takes(update(backup, 8, payload = 2))
        start().crashed(IllegalStateException())
        assertRuns("1.4.2")
        val app = start()
        assertRuns(null)
        assertFalse(app.takes(update(daily, 9, payload = 1)), "it stays without a say")
    }

    /** There is no space for a second copy of the update, but for the few bytes of the memory. */
    @Test
    fun `an ended key does not come back when the disk is full`() {
        start().takes(update(daily, 1, payload = 1))
        start().confirm()
        assertTrue(start().takes(update(backup, 2, payload = 2)))
        val inTheWay = java.io.File(directory, "${(1L shl 56) or 2}.ovd/file")
        inTheWay.parentFile.mkdirs()
        inTheWay.writeText("")
        start()
        assertRuns(null)
        assertContains(events.problem.orEmpty(), "cannot store update 2")
        inTheWay.parentFile.deleteRecursively()
        start()
        assertRuns("1.4.2")
    }

    /** Both wait: the app has not started since the first one arrived. */
    @Test
    fun `an update that waits gives way to one of a later key`() {
        val app = start()
        assertTrue(app.takes(update(daily, 100, payload = 1)))
        assertTrue(app.takes(update(backup, 5, payload = 2)))
        assertFalse(app.takes(update(daily, 101, payload = 1)))
        start()
        assertRuns("1.4.2")
    }

    /** The owner withdraws an update, and publishes a repair before the app has started again. */
    @Test
    fun `what has ended does not come back after the next update`() {
        val ends =
            listOf(
                update(daily, 2, payload = Signed.NOTHING),
                update(daily, 2L or SignedUpdate.BACK, payload = 3),
            )
        for (end in ends) {
            assertTrue(start().takes(update(daily, 1, payload = 1)))
            val app = start().also { it.confirm() }
            assertRuns("1.4.1")
            assertTrue(app.takes(end))
            assertTrue(app.takes(update(daily, 4, payload = 4)))
            assertTrue(app.takes(update(daily, 5, payload = 5)))
            start().crashed(IllegalStateException())
            assertRuns("1.4.5")
            start()
            assertRuns(null)
            assertFalse("ended" in directory.list().orEmpty())
            directory.listFiles().orEmpty().filter { it.name != "lock" }.forEach { it.delete() }
        }
    }

    @Test
    fun `a later update that is lost does not bring back what has ended`() {
        assertTrue(start().takes(update(daily, 1, payload = 1)))
        val app = start().also { it.confirm() }
        assertTrue(app.takes(update(daily, 3, payload = Signed.NOTHING)))
        assertTrue(app.takes(update(daily, 4, payload = 4)))
        java.io.File(directory, "next").writeText("damaged")
        val shipped = start()
        assertRuns(null)
        assertFalse(shipped.takes(update(daily, 2, payload = 2)), "older than the end")
        assertTrue(shipped.takes(update(daily, 5, payload = 5)))
        start().crashed(IllegalStateException())
        start()
        assertRuns(null)
    }

    @Test
    fun `an end that does not fit on the disk still counts`() {
        val ends =
            listOf(
                update(daily, 3, payload = Signed.NOTHING),
                update(daily, 3L or SignedUpdate.BACK, payload = 3),
                update(backup, 3, payload = 3),
            )
        for (end in ends) for (isFirst in listOf(false, true)) {
            if (!isFirst) {
                assertTrue(start().takes(update(daily, 1, payload = 1)))
                start().confirm()
            }
            val app = start()
            assertTrue(app.takes(update(daily, 2, payload = 2)))
            whileFull { assertEquals(UpdateEvent.Kind.STORAGE, app.accept(end).kind) }
            val next = start()
            assertRuns(null)
            assertFalse(next.takes(update(daily, 2, payload = 2)), "it has ended")
            val isKeyOver = end.contentEquals(ends.last())
            val kind = if (isKeyOver) UpdateEvent.Kind.REFUSED else UpdateEvent.Kind.UP_TO_DATE
            assertEquals(kind, next.accept(update(daily, 2, payload = 2)).kind)
            assertTrue(next.takes(end))
            directory.listFiles().orEmpty().filter { it.name != "lock" }.forEach { it.delete() }
        }
    }

    @Test
    fun `only the first update of a later key ends others`() {
        assertTrue(start().takes(update(daily, 1, payload = 1)))
        val app = start().also { it.confirm() }
        assertTrue(app.takes(update(backup, 2, payload = 2)))
        whileFull {
            val event = app.accept(update(backup, 3, payload = 3))
            assertEquals(UpdateEvent.Kind.STORAGE, event.kind)
        }
        start()
        assertRuns("1.4.2")
    }

    private fun whileFull(action: () -> Unit) {
        val inTheWay = java.io.File(directory, "next.new/file")
        inTheWay.parentFile.mkdirs()
        inTheWay.writeText("")
        action()
        inTheWay.parentFile.deleteRecursively()
    }

    /** A process that runs something else has got the repair first. */
    @Test
    fun `what ends an update counts, also if a newer one was faster`() {
        val end = update(daily, 2, payload = Signed.NOTHING)
        for (isTaken in listOf(false, true)) {
            assertTrue(start().takes(update(daily, 1, payload = 1)))
            var app = start().also { it.confirm() }
            assertTrue(app.takes(update(daily, 3, payload = 3)))
            if (isTaken) app = start()
            assertEquals(!isTaken, app.takes(end))
            if (!isTaken) app = start()
            app.crashed(IllegalStateException())
            start()
            assertRuns(null)
            directory.listFiles().orEmpty().filter { it.name != "lock" }.forEach { it.delete() }
        }
    }

    @Test
    fun `an app that is back at an update hears that it has ended`() {
        assertTrue(start().takes(update(daily, 1, payload = 1)))
        assertTrue(start().also { it.confirm() }.takes(update(daily, 3, payload = 3)))
        start().crashed(IllegalStateException())
        val app = start()
        assertRuns("1.4.1")
        val event = app.accept(update(daily, 2, payload = Signed.NOTHING))
        assertEquals(UpdateEvent.Kind.READY, event.kind)
        assertEquals(null, event.update)
        val next = start()
        assertRuns(null)
        assertFalse(next.takes(update(daily, 2, payload = Signed.NOTHING)), "no reason any more")
    }

    /** The app fetches one itself, and gets the other one from Overdub. */
    @Test
    fun `of two updates that arrive at once the newer one stays`() {
        val app = start()
        for (number in 1L..60) {
            val both =
                listOf(update(daily, 2 * number, payload = 1), update(daily, 2 * number + 1, 2))
            val begin = java.util.concurrent.CyclicBarrier(2)
            both
                .map {
                    kotlin.concurrent.thread {
                        begin.await()
                        app.accept(it)
                    }
                }
                .forEach { it.join() }
            val next = java.io.File(directory, "next").readBytes()
            assertEquals(2 * number + 1, SignedUpdate.of(next).number)
        }
    }

    /** Only the keys are different, so the code and with it the ID of the build is the same. */
    @Test
    fun `after the next store build the backup key goes on as the first one`() {
        val next = newKey()
        start().takes(update(backup, 9, payload = 1))
        start().confirm()
        val app = start(backup, next)
        assertTrue(app.takes(update(backup, 10, payload = 2)))
        start(backup, next)
        assertRuns("1.4.2")
    }

    @Test
    fun `flags of a later version are not ignored`() {
        assertFalse(start().takes(update(daily, 7L or (1L shl 60), payload = 1)))
        assertContains(events.problem.orEmpty(), "newer version of Overdub")
    }

    @Test
    fun `an app may change its own list of keys later`() {
        val list = mutableListOf(pointOf(daily), pointOf(backup))
        val keys = TrustedKeys(list)
        val before = keys.id
        list.clear()
        assertEquals(before, keys.id)
        assertEquals(5, keys.orderOf(SignedUpdate.of(update(daily, 5, payload = 1))))
    }

    @Test
    fun `a wrong key is noticed at the first start`() {
        val good = pointOf(daily)
        // another letter in the middle, as somebody copies it by hand
        val typo = good.replaceRange(40, 41, if (good[40] == 'A') "B" else "A")
        repeat(50) { TrustedKeys(listOf(pointOf(newKey()))) }
        for (wrong in
            listOf(
                emptyList(),
                listOf(good, typo),
                listOf(good, "AAAA"),
                listOf(good, ""),
                listOf(good, good),
                listOf("https://example.com"),
            )) {
            assertFailsWith<IllegalArgumentException>("$wrong") { TrustedKeys(wrong) }
        }
    }
}
