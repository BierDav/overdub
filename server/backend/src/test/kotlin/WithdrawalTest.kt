package at.quickme.overdub.server

import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.console.App
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Rollout
import at.quickme.overdub.console.State
import at.quickme.overdub.console.Step
import at.quickme.overdub.console.Stop
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The app as it was shipped, for everybody at once, also against somebody who has stolen the key.
 */
internal class WithdrawalTest : TestServer() {
    @Test
    fun `a withdrawal reaches everybody at once, whatever the plan says`() = test {
        connect(Plan(listOf(Step(1, approval = true), Step(100)), Stop(devices = 0)))
        publish(BUILD, OTHER)
        act("resume")
        number += 10
        withdraw(more = "&others=stay")
        assertTrue((1..50).all { device(it) == number })
        assertEquals(State.DONE, rollout().state)
        assertTrue((1..50).all { device(it, build = OTHER) != number })
        val last = get("/shop/rollouts/last", "Authorization" to "Bearer ${token()}")
        assertEquals("$number", last.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, get("/shop/rollouts/last").status)

        // it can say about itself that it has no name, as the shipped app does
        for (code in listOf(update(BUILD), update(BUILD, name = ""))) {
            val refused = publish(listOf(signed(BUILD, number + 10, code)), to = "withdrawals")
            assertContains(refused.bodyAsText(), "Only the app as it was shipped")
        }
        val back = signed(BUILD, number + 11 or SignedUpdate.BACK)
        val both = publish(listOf(signed(BUILD, number + 10), back), to = "withdrawals")
        assertContains(both.bodyAsText(), "Only the app as it was shipped")
    }

    @Test
    fun `a way back with code is not called the shipped app`() = test {
        connect()
        number += 10
        val back = signed(BUILD, number + 1 or SignedUpdate.BACK, update(BUILD, name = ""))
        publish(listOf(signed(BUILD, number, update(BUILD)), back))
        assertEquals("without a name", rollout().undo)
    }

    /** The way back can contain anything, and the same key has signed it. */
    @Test
    fun `a withdrawal comes before the way back of an update that was taken back`() = test {
        connect()
        val update = publish()
        for (id in 1..2) {
            device(id)
            device(id, "running $update worked")
        }
        act("undo")
        assertEquals(update + 1 or SignedUpdate.BACK, device(1, "running $update worked"))
        number += 10
        withdraw()
        val end = number
        assertEquals(end, device(1, "running $update worked"))
        // the other one was not there, and comes back after everything has been repaired
        number += 10
        val files = listOf(signed(BUILD, number), signed(BUILD, number + 1 or SignedUpdate.BACK))
        val answer = publish(files).bodyAsText()
        assertTrue("--before" !in answer, "there is nothing to go back to: $answer")
        repeat(22) { publish() }
        assertEquals(end, device(2, "running $update worked"))
        assertEquals(end, device(2, "running $update worked"), "it did not arrive")
        assertEquals(number, device(2))
    }

    @Test
    fun `a repair that pauses does not hide the withdrawal`() = test {
        connect()
        val update = publish()
        // the second one has it on the disk for its next start
        for (id in 1..2) device(id)
        device(1, "running $update worked")
        number += 10
        withdraw()
        val end = number
        val repair = publish()
        assertEquals(repair, device(2))
        act("pause")
        assertEquals(end, device(1, "running $update worked"))
        assertEquals(end, device(2))
    }

    /** With one, nobody could publish any more, and the backup key could end nothing. */
    @Test
    fun `an APK with a number far ahead blocks nobody`() = test {
        connect()
        val auth = "Authorization" to "Bearer ${token()}"
        val highest = SignedUpdate.BACK - 1
        val apk = ByteArray(10)
        for (at in listOf(highest, time + 10.days.inWholeMilliseconds)) {
            val hash = MessageDigest.getInstance("SHA-256").digest(apk).toHexString()
            val release = ApkRelease("a.b", "x", 1, "1", 26, 10, hash, "b".repeat(64), at)
            val metadata = signed(BUILD, at, release.payload())
            val body = ByteBuffer.allocate(4).putInt(metadata.size).array() + metadata + apk
            assertContains(post("/shop/apk", body, auth).bodyAsText(), "clock")
        }
        // an earlier server has taken it
        val update = publish()
        db.use { run("UPDATE rollouts SET number = ? WHERE number = ?", highest, update) }
        db.use { run("UPDATE rollouts SET feed = 'apk/a.b/x', track = 'x'") }
        assertEquals("0", get("/shop/rollouts/last", auth).bodyAsText())
        number += 10
        withdraw()
        assertEquals(number, device(1))
        assertEquals("$number", get("/shop/rollouts/last", auth).bodyAsText())
        publish()
    }

    /** No app takes it, and no number would be higher. */
    @Test
    fun `an update with an unknown flag blocks nobody`() = test {
        connect()
        val highest = (1L shl 57) or time
        assertEquals(
            HttpStatusCode.BadRequest,
            publish(listOf(signed(BUILD, highest, update(BUILD)))).status,
        )
        // an earlier server has taken it
        val update = publish()
        db.use { run("UPDATE rollouts SET number = ? WHERE number = ?", highest, update) }
        number += 10
        assertEquals(
            HttpStatusCode.BadRequest,
            publish(listOf(signed(BUILD, number)), to = "withdrawals", more = "&others=stay")
                .status,
        )
        // a second start finds everything done
        repeat(2) { Database(url).use {} }
        assertNull(device(1))
        withdraw()
        assertEquals(number, device(1))
        // the owner still sees what has happened
        val rejected = ask<App>("GET", "/apps/shop").rollouts.last()
        assertEquals(State.REPLACED, rejected.state)
        assertContains(rejected.reason.orEmpty(), "Rejected, nobody gets it")
        assertContains(rejected.reason.orEmpty(), "$highest")
        val details = ask<Rollout>("GET", "/rollouts/${rejected.id}")
        assertEquals(1, details.events.count { it.text == "rejected" })
        assertEquals(1, details.builds.size)
    }

    /** beta.9 did not look at the clock, and nothing could follow. */
    @Test
    fun `an update with a number far ahead blocks nobody`() = test {
        connect()
        val highest = SignedUpdate.BACK - 1
        val update = publish()
        db.use { run("UPDATE rollouts SET number = ? WHERE number = ?", highest, update) }
        assertEquals(update, device(1))
        // a second start finds everything done
        repeat(2) { Database(url).use {} }
        assertNull(device(2))
        number += 10
        withdraw()
        assertEquals(number, device(1, "running $highest worked"))
        assertEquals(number, device(2))
        val rejected = ask<App>("GET", "/apps/shop").rollouts.last()
        assertEquals(State.REPLACED, rejected.state)
        assertContains(rejected.reason.orEmpty(), "its number $highest is far ahead")
        assertEquals(
            1,
            ask<Rollout>("GET", "/rollouts/${rejected.id}").events.count { it.text == "rejected" },
        )
    }

    /** With SQLite there is only one server for a file. */
    @Test
    fun `two servers may start at once with PostgreSQL`() = test {
        if (url.startsWith("jdbc:sqlite:")) return@test
        connect()
        val update = publish()
        db.use {
            run(
                """INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan,
                created_by, created_at) SELECT 'x' || n, app, title, ? + n, 'DONE', 0, 1, plan,
                'x', 1 FROM rollouts, generate_series(1, 3000) n WHERE number = ?""",
                1L shl 57,
                update,
            )
        }
        withContext(Dispatchers.IO) { repeat(3) { launch { Database(url).use {} } } }
        assertEquals(3000, db.use { count("SELECT count(*) FROM rollouts WHERE number < 0") })
        assertEquals(update, device(1))
    }

    /** Then every number is far ahead, but not of the time when the server took it. */
    @Test
    fun `a server whose clock is behind keeps its updates`() = test {
        connect()
        val update = publish()
        val later = System.currentTimeMillis() + 1000.days.inWholeMilliseconds
        db.use { run("UPDATE rollouts SET number = ?, created_at = ?", later, later - 5) }
        Database(url).use {}
        assertEquals(update, device(1))
        db.use { run("UPDATE rollouts SET created_at = ?", update) }
        Database(url).use {}
        assertNull(device(1))
    }

    /** The server of before can run in between, and takes the same file once more. */
    @Test
    fun `it starts although the number of a rejected update is taken`() = test {
        connect()
        val highest = 1L shl 57
        suspend fun take(number: Long) {
            val update = publish()
            db.use { run("UPDATE rollouts SET number = ? WHERE number = ?", number, update) }
        }
        take(-highest)
        repeat(3) {
            take(highest)
            Database(url).use {}
        }
        val rejected = ask<App>("GET", "/apps/shop").rollouts
        assertEquals(4, rejected.size)
        assertTrue(rejected.all { it.state == State.REPLACED && "Rejected" in it.reason.orEmpty() })
        assertEquals(
            3,
            rejected.count { "$highest" in it.reason.orEmpty().replace("-$highest", "") },
        )
        // one that waited has had another reason
        db.use {
            run(
                "UPDATE rollouts SET state = 'RUNNING', reason = 'waits' WHERE number = ?",
                -highest,
            )
        }
        Database(url).use {}
        assertTrue(ask<App>("GET", "/apps/shop").rollouts.none { it.reason == "waits" })
        assertEquals(HttpStatusCode.OK, publish(listOf(signed(BUILD, 9))).status)
    }

    @Test
    fun `the list of builds is complete and safe to copy`() = test {
        connect()
        number += 10
        publish(listOf(BUILD, OTHER).map { signed(it, number, update(it)) })
        // this looks like the end of the other one, but nobody has got it
        number += 10
        publish(listOf(signed(OTHER, number)))
        val command = "$(touch /tmp/x)"
        number += 10
        val refused = publish(listOf(signed(command, number)))
        assertContains(refused.bodyAsText(), "Invalid build")
        // an earlier server has taken it
        db.use {
            run(
                """INSERT INTO files (name, rollout, build, label, is_back, content)
                SELECT 'x', id, ?, 'x', 0, ? FROM rollouts WHERE number = ?""",
                command,
                ByteArray(1),
                number - 10,
            )
            // they would come first, and leave no room
            for (i in 1..1_001) run(
                """INSERT INTO files (name, rollout, build, label, is_back, content)
                SELECT 'x', id, ?, 'x', 0, ? FROM rollouts WHERE number = ?""",
                i.toString().padStart(16, '!'),
                ByteArray(1),
                number - 10,
            )
        }
        val list = publish(listOf(signed(BUILD, number)), to = "withdrawals").bodyAsText()
        assertEquals(OTHER, list.lines().last())
    }

    /** The thief knows how to withdraw, too, and devices may already run something newer. */
    @Test
    fun `a withdrawal of an earlier key hides nothing`() = test {
        connect()
        number += 10
        publish(listOf(BUILD, OTHER).map { signed(it, number, update(it)) })
        number += 10
        withdraw(OTHER, more = "&others=stay")
        newKey()
        number += 10
        val refused = publish(listOf(signed(BUILD, number)), to = "withdrawals")
        assertEquals(OTHER, refused.bodyAsText().lines().last())
        val both = listOf(BUILD, OTHER).map { signed(it, number) }
        assertEquals(HttpStatusCode.OK, publish(both, to = "withdrawals").status)
        number += 10
        withdraw()
    }

    @Test
    fun `made-up builds do not hide those of the releases`() = test {
        connect()
        number += 10
        publish(listOf(BUILD, OTHER).map { signed(it, number, update(it)) })
        db.use {
            repeat(1_001) {
                run(
                    """INSERT INTO files (name, rollout, build, label, is_back, content)
                    SELECT 'x', id, ?, 'x', 0, ? FROM rollouts WHERE number = ?""",
                    it.toString().padStart(16, '0'),
                    ByteArray(1),
                    number,
                )
            }
        }
        number += 10
        val list = publish(listOf(signed(OTHER, number)), to = "withdrawals").bodyAsText().lines()
        // the repository has a release with it
        assertEquals(BUILD, list[1].substringBefore(' '))
        assertEquals(1_000, list[1].split(' ').size)
        assertContains(list[2], "even more")
    }

    /**
     * Rows in the database have it. With another text, old withdrawals would not count any more.
     */
    @Test
    fun `the plan of a withdrawal stays the same text`() =
        assertEquals("""{"steps":[{"percent":100,"hours":0}]}""", AT_ONCE)

    @Test
    fun `a withdrawal says which builds it leaves on their updates`() = test {
        connect()
        number += 10
        val both = listOf(BUILD, OTHER).map { signed(it, number, update(it)) }
        assertEquals(HttpStatusCode.OK, publish(both).status)
        val update = number
        pass(2)
        number += 10
        val refused = publish(listOf(signed(BUILD, number)), to = "withdrawals")
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertContains(refused.bodyAsText(), OTHER)
        assertEquals(update, device(1))
        val left = publish(listOf(signed(BUILD, number)), to = "withdrawals", more = "&others=stay")
        assertContains(left.bodyAsText(), "keep their updates: $OTHER")
        assertEquals(update, device(2, build = OTHER))
        number += 10
        // the first one is at the end already
        withdraw(OTHER)
        assertEquals(number, device(2, "running $update worked", build = OTHER))
    }

    @Test
    fun `a typo in a build ends no rollout`() = test {
        connect()
        val update = publish()
        number += 10
        val typo = "ffffffffffffffff"
        val other = "eeeeeeeeeeeeeeee"
        val files = listOf(BUILD, typo, other).map { signed(it, number) }
        val refused = publish(files, to = "withdrawals")
        assertContains(refused.bodyAsText(), "typos, or leave them out.\n$typo $other")
        assertEquals(State.RUNNING, rollout().state)
        assertEquals(update, device(1))
        // an app of it that has never got an update can lose the first key, too
        device(2, build = typo)
        withdraw(typo, more = "&others=stay")
        assertEquals(number, device(2, build = typo))
    }
}
