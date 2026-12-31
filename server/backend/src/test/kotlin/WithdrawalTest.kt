package at.quickme.overdub.server

import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.console.App
import at.quickme.overdub.console.Plan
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
import kotlin.time.Duration.Companion.hours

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

    /** What an earlier server has taken: it knew nothing of the clock, of flags and of the key. */
    private suspend fun Server.earlier(update: Long, number: Long = update) = db.use {
        run(
            "UPDATE rollouts SET number = ?, key_since = NULL WHERE number = ?",
            number,
            update,
        )
    }

    /** It can still run next to this one for a while, so they also come after the start. */
    @Test
    fun `no number that an earlier server has taken blocks anybody`() = test {
        connect()
        for (highest in listOf(SignedUpdate.BACK - 1, (1L shl 57) or time)) {
            assertEquals(
                HttpStatusCode.BadRequest,
                publish(listOf(signed(BUILD, highest, update(BUILD)))).status,
            )
            val update = publish(BUILD, OTHER)
            assertEquals(update, device(1))
            earlier(update, highest)
            // nothing is left to do for a start, however often
            repeat(2) { Database(url).close() }
            assertNull(device(2))
            // whoever has it is not forgotten
            assertContains(
                publish(listOf(signed(OTHER, number + 5)), to = "withdrawals").bodyAsText(),
                BUILD,
            )
            number += 10
            val both = listOf(BUILD, OTHER).map { signed(it, number) }
            assertEquals(HttpStatusCode.OK, publish(both, to = "withdrawals").status)
            assertEquals(number, device(1, "running $highest worked"))
            assertEquals(number, device(2))
            // the owner still sees what has happened
            val all = ask<App>("GET", "/apps/shop").rollouts
            assertContains(all.last().reason.orEmpty(), "far ahead")
            // and can go on, also back
            val repair = publish()
            assertEquals(repair, device(1, "running $number worked"))
            assertEquals(State.UNDONE, act("undo").state)
            db.use { run("DELETE FROM rollouts") }
        }
    }

    /** As with the apps, the key counts first. */
    @Test
    fun `nothing of an earlier key is newer than something of the current one`() = test {
        connect()
        val stolen = publish()
        assertEquals(stolen, device(1))
        // a day ahead, the most that is taken
        val ahead = time + 1.days.inWholeMilliseconds
        db.use { run("UPDATE rollouts SET number = ? WHERE number = ?", ahead, stolen) }
        newKey()
        assertEquals(stolen, device(2))
        number += 10
        withdraw()
        assertEquals(number, device(1, "running $ahead worked"))
        assertEquals(number, device(2))
        assertEquals(number, device(3))
        val end = number
        val repair = publish()
        // the end comes first, whatever is there after it
        assertEquals(end, device(1, "running $ahead worked"))
        assertEquals(repair, device(1, "running $end worked"))
        assertEquals(repair, device(3))
        assertEquals(1, ask<App>("GET", "/apps/shop").rollouts.count { it.state == State.RUNNING })
    }

    /**
     * An earlier release trusts the keys one and two, the next one two and three. The place of a
     * key in their lists is not the same, so the server goes by when its owner has entered it.
     */
    @Test
    fun `releases may trust different lists of keys`() = test {
        connect()
        val first = publish(BUILD, OTHER)
        assertEquals(first, device(1))
        newKey()
        // the earlier release has had both keys, the later one trusts only the second of them
        val second = publish(OTHER)
        assertEquals(first, device(1, "running $first worked"))
        assertEquals(second, device(2, build = OTHER))
        assertEquals(second, device(3, "running $first worked", build = OTHER))
        val refused = publish(listOf(signed(OTHER, number + 5)), to = "withdrawals")
        assertEquals(BUILD, refused.bodyAsText().lines().last())
        newKey()
        number += 10
        val both = listOf(BUILD, OTHER).map { signed(it, number) }
        assertEquals(HttpStatusCode.OK, publish(both, to = "withdrawals").status)
        assertEquals(number, device(1, "running $first worked"))
        assertEquals(number, device(2, "running $second worked", build = OTHER))
    }

    /** Then this one does not know since when, and the clock there may have been ahead. */
    @Test
    fun `the key may have been changed on the earlier server`() = test {
        for (stolen in listOf(SignedUpdate.BACK - 1, time + 1.hours.inWholeMilliseconds)) {
            connect()
            earlier(publish(), stolen)
            // it looks like a withdrawal
            db.use { run("UPDATE rollouts SET state = 'DONE', plan = ?", AT_ONCE) }
            db.use { run("UPDATE files SET label = ''") }
            newKey()
            // what the first start leaves, see MigrationTest
            db.use { run("UPDATE apps SET key_since = 1") }
            number += 10
            withdraw()
            assertEquals(number, device(1, "running $stolen worked"))
            assertEquals(number, device(2))
            // a server that goes back for a while and publishes: only the next one goes out
            val end = number
            earlier(publish())
            assertEquals(end, device(3))
            val next = publish()
            assertEquals(next, device(3))
            db.use { run("DELETE FROM apps") }
        }
    }

    /** A thief leaves no room for a number and its neighbours [around] a time. */
    private suspend fun Server.fill(around: Long) = db.use {
        for (number in around - 3_000..around + 3_000 step 3) run(
            """INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan, created_by, created_at)
            SELECT 'x' || ?, id, 'Full', ?, 'REPLACED', 0, 1, plan, 'x', ? FROM apps""",
            "$number",
            number,
            time + 60_000,
        )
    }

    /** A track has a key of its own. So its numbers have to rise when the one of Main changes. */
    @Test
    fun `a track counts on from its own numbers, and Main not from those`() = test {
        connect()
        publish()
        newKey()
        val day = time + 1.days.inWholeMilliseconds
        val ahead = day - 3_500
        db.use {
            run(
                """INSERT INTO tracks (app, name, branch, title, commit_id, changes, machine, updated_at)
                VALUES ('shop', 'camera', 'camera', '', 'a', 0, 'CI', 1)"""
            )
            run(
                """INSERT INTO rollouts (id, app, track, title, number, state, step, step_since, plan, created_by, created_at, key_since)
                SELECT 't', id, 'camera', 'Camera', ?, 'DONE', 0, 1, plan, 'CI', 1, key_since FROM apps""",
                ahead,
            )
        }
        fill(day)
        val (track, main) =
            db.use {
                lastNumber("shop", time, branch = "camera") to lastNumber("shop", time)
            }
        assertEquals(ahead, track)
        assertTrue(main < time + 1.hours.inWholeMilliseconds, "$main at $time")
    }

    /** All that comes after the last number is taken then, and it goes on with the time. */
    @Test
    fun `a thief who fills the numbers does not keep the owner waiting`() = test {
        connect()
        val auth = "Authorization" to "Bearer ${token()}"
        publish()
        val day = time + 1.days.inWholeMilliseconds
        suspend fun next() = get("/shop/rollouts/last", auth).bodyAsText().toLong() + 2
        fill(day)
        newKey()
        // as the command line does: there is time to sign, and the numbers from now on are free
        number = next()
        assertTrue(number in time + 500_000..time + 700_000, "$number at $time")
        withdraw()
        assertEquals(number, device(1, "running ${day + 3_000} worked"))
        // here as well, and what comes next is still newer than the withdrawal
        fill(number + 3_002)
        val end = number
        number = next()
        assertTrue(number > end + 6_000, "$number after $end")
        assertEquals(
            HttpStatusCode.OK,
            publish(listOf(signed(BUILD, number, update(BUILD)))).status,
        )
        assertEquals(number, device(2))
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
