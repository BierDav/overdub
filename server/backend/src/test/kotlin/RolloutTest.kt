package at.quickme.overdub.server

import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.console.App
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Rollout
import at.quickme.overdub.console.Seen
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/** Which device gets what, and when a rollout goes on or stops. */
internal class RolloutTest : TestServer() {
    @Test
    fun `it goes from step to step, and a device keeps its place`() = test {
        connect(
            Plan(
                listOf(Step(10, hours = 24), Step(50, hours = 24), Step(100, hours = 24)),
                Stop(devices = 5),
            )
        )
        val update = publish()
        val first = (1..400).filter { device(it) == update }
        assertTrue(first.size in 20..70, "10 % of 400 are ${first.size}")

        pass(24)
        assertEquals(0, rollout().step, "nobody has run it yet")
        assertContains(rollout().reason.orEmpty(), "waits until 5 devices")
        first.forEach { device(it, "running $update worked") }
        pass(0)
        assertEquals(1, rollout().step)

        val second = (1..400).filter { device(it) == update }
        assertTrue(
            second.size in 150..250 && second.containsAll(first),
            "50 % of 400 are ${second.size}",
        )
        pass(24)
        assertEquals(400, (1..400).count { device(it) == update })
        pass(24)
        val end = rollout()
        assertEquals(State.DONE, end.state)
        assertEquals(400, end.eligible)
        assertEquals(first.size, end.worked)
        assertEquals(first.size, end.history.last().devices)

        publish()
        assertNotEquals(
            first,
            (1..400).filter { device(it) == number },
            "not always the same ones go first",
        )
    }

    @Test
    fun `it pauses when too many devices go back, and only people take it back`() = test {
        connect(Plan(listOf(Step(100, hours = 24)), Stop(failed = 10.0, devices = 0)))
        val update = publish()
        (1..20).forEach {
            device(it)
            device(it, "running $update new")
        }
        val crash =
            arrayOf(
                "failed $update",
                "crash $update",
                "java.lang.IllegalStateException",
                "    in shop.total",
            )
        device(1, *crash)
        device(2, *crash)
        device(2, *crash)
        assertEquals(
            State.RUNNING,
            rollout().state,
            "two of 20 are not more than 10 %, and one of them told it twice",
        )
        assertNull(device(1), "it went back by itself and does not get it again")
        device(3, *crash)
        rollout().run {
            assertEquals(State.PAUSED, state)
            assertContains(reason.orEmpty(), "3 devices went back, 15 %")
            assertEquals(3, crashes.single().devices)
            assertContains(crashes.single().trace, "in shop.total")
            assertEquals("", undo, "to the app as it was shipped")
        }
        assertNull(device(99), "nobody new gets it")
        assertEquals(update, device(4, "running $update new"), "whoever has it keeps it")

        act("resume")
        pass(0)
        assertEquals(State.RUNNING, rollout().state, "these three are known")
        act("undo")
        assertEquals(update + 1 or SignedUpdate.BACK, device(4, "running $update worked"))
        assertNull(device(99))
        assertEquals(
            HttpStatusCode.Conflict,
            send("POST", "/rollouts/${rollout().id}/resume").status,
        )
        assertEquals(listOf("Jane", "Jane", null, "CI"), rollout().events.map { it.who })
    }

    @Test
    fun `a report about an update that the device never got counts nothing`() = test {
        connect(Plan(listOf(Step(100, hours = 24)), Stop(failed = 0.0, devices = 0)))
        val update = publish()
        (1..50).forEach { device(it, "failed $update", "crash $update", "made up", build = OTHER) }
        assertEquals(State.RUNNING, rollout().state)
        assertEquals(0, rollout().failed)
        assertEquals(emptyList(), rollout().crashes)
    }

    /** Otherwise nothing could be published until that time has come. */
    @Test
    fun `an update from the future is refused`() = test {
        connect()
        val answer = publish(listOf(signed(BUILD, time + 2 * 24 * 60 * 60 * 1000)))
        assertEquals(HttpStatusCode.BadRequest, answer.status)
        assertContains(answer.bodyAsText(), "clock")
        publish()
    }

    @Test
    fun `a new version from the store begins again`() = test {
        connect()
        val update = publish(BUILD, OTHER)
        device(1)
        device(1, "running $update worked")
        assertEquals(update, device(1, build = OTHER))
        assertEquals(update, device(1, "running $update worked", build = OTHER))
        assertEquals(listOf(0, 1), rollout().builds.map { it.devices })
    }

    @Test
    fun `what was taken back goes away before anything newer comes`() = test {
        connect()
        val first = publish()
        device(1)
        device(1, "running $first worked")
        act("undo")
        val second = publish()
        assertEquals(first + 1 or SignedUpdate.BACK, device(1, "running $first worked"))
        assertEquals(second, device(1))
    }

    @Test
    fun `a device that was away for many rollouts still gets the way back`() = test {
        connect()
        val first = publish()
        device(1)
        device(1, "running $first worked")
        act("undo")
        repeat(22) { publish() }
        assertEquals(first + 1 or SignedUpdate.BACK, device(1, "running $first worked"))
        assertEquals(number, device(1))
    }

    @Test
    fun `a device that went back by itself keeps the update before`() = test {
        connect()
        val first = publish()
        device(1)
        device(1, "running $first worked")
        val second = publish()
        assertEquals(second, device(1, "running $first worked"))
        act("undo")
        assertEquals(first, device(1, "running $first worked", "failed $second"))
    }

    @Test
    fun `it does not go on while nobody has the new version yet`() = test {
        connect(Plan(listOf(Step(1, hours = 1), Step(100, hours = 1)), Stop(devices = 20)))
        publish()
        repeat(5) { pass(24) }
        assertEquals(0, rollout().step)
    }

    @Test
    fun `an approval is only for what was on the screen`() = test {
        val stop = Stop(devices = 0)
        connect(Plan(listOf(Step(1), Step(10), Step(100, approval = true)), stop))
        publish()
        val seen = rollout()
        suspend fun goOn(body: String?) = send("POST", "/rollouts/${seen.id}/continue", body).status
        val body = Json.encodeToString(Seen(seen.step, seen.plan, seen.stepSince))
        // somebody else makes the next step larger
        val other = Json.encodeToString(Plan(listOf(Step(1), Step(100)), stop))
        assertEquals(HttpStatusCode.OK, send("PUT", "/rollouts/${seen.id}/plan", other).status)
        assertEquals(HttpStatusCode.Conflict, goOn(body))
        val before = Json.encodeToString(seen.plan)
        assertEquals(HttpStatusCode.OK, send("PUT", "/rollouts/${seen.id}/plan", before).status)
        assertEquals(HttpStatusCode.Conflict, goOn(null))
        assertEquals(HttpStatusCode.OK, goOn(body))
        assertEquals(HttpStatusCode.Conflict, goOn(body), "the timer or a second click")
        assertEquals(1, rollout().step)
    }

    @Test
    fun `it stays under watch until enough devices have run it`() = test {
        connect(Plan(listOf(Step(100, hours = 1)), Stop(devices = 3)))
        val update = publish()
        repeat(3) { pass(24) }
        assertEquals(State.RUNNING, rollout().state)
        assertContains(rollout().reason.orEmpty(), "It stays under watch until 3 devices")
        (1..3).forEach {
            device(it)
            device(it, "running $update worked")
        }
        pass(0)
        assertEquals(State.DONE, rollout().state)
    }

    @Test
    fun `groups go first, and a step can wait for people`() = test {
        connect(
            Plan(
                listOf(
                    Step(groups = listOf("staff"), hours = 1),
                    Step(100, hours = 1, approval = true),
                ),
                Stop(devices = 1),
            )
        )
        val update = publish()
        assertNull(device(1))
        assertEquals(update, device(2, "group staff"))
        device(2, "group staff", "running $update worked")
        pass(1)
        assertEquals(State.WAITING, rollout().state)
        assertNull(device(1))
        assertEquals(
            update,
            device(2, "running $update worked"),
            "it left the group, but has the update",
        )
        act("continue")
        assertEquals(update, device(1))
        pass(1)
        assertEquals(State.DONE, rollout().state)
    }

    @Test
    fun `nobody gets it before the first step is approved`() = test {
        connect(Plan(listOf(Step(100, approval = true)), Stop(devices = 0)))
        val update = publish()
        assertEquals(State.PAUSED, rollout().state)
        assertNull(device(1))
        act("resume")
        assertEquals(update, device(1))
    }

    @Test
    fun `the first step is only approved as it was on the screen`() = test {
        val stop = Stop(devices = 0)
        connect(Plan(listOf(Step(1, hours = 24, approval = true), Step(10), Step(100)), stop))
        val update = publish()
        val seen = rollout()
        suspend fun resume(plan: Plan) =
            Json.encodeToString(Seen(seen.step, plan, seen.stepSince)).let {
                send("POST", "/rollouts/${seen.id}/resume", it).status
            }
        // somebody else lets the next step reach everybody at once
        val other = Plan(listOf(Step(1, hours = 0, approval = true), Step(100)), stop)
        val changed = send("PUT", "/rollouts/${seen.id}/plan", Json.encodeToString(other))
        assertEquals(HttpStatusCode.OK, changed.status, changed.bodyAsText())
        assertEquals(HttpStatusCode.Conflict, resume(seen.plan))
        pass(0)
        assertEquals(State.PAUSED, rollout().state)
        assertTrue((1..50).none { device(it) == update })
        assertEquals(HttpStatusCode.OK, resume(other))
    }

    @Test
    fun `resuming is only for the pause that was on the screen`() = test {
        connect(Plan(listOf(Step(50, hours = 24), Step(100)), Stop(failed = 2.0, devices = 0)))
        val update = publish()
        fun screen(it: Rollout) = Json.encodeToString(Seen(it.step, it.plan, it.stepSince))
        suspend fun resume(body: String) =
            send("POST", "/rollouts/${rollout().id}/resume", body).status
        act("pause")
        val first = rollout()
        time += 1
        assertEquals(HttpStatusCode.OK, resume(screen(first)))
        act("pause")
        assertEquals(first.reason, rollout().reason, "the same words, but another pause")
        assertEquals(HttpStatusCode.Conflict, resume(screen(first)))

        time += 1
        act("resume")
        val with = (1..40).filter { device(it) == update }.take(3)
        with.forEach { device(it, "running $update new") }
        with.forEach { device(it, "failed $update") }
        assertContains(rollout().reason.orEmpty(), "3 devices went back")
        assertEquals(HttpStatusCode.Conflict, resume(screen(first)))
        assertEquals(State.PAUSED, rollout().state)
        assertEquals(HttpStatusCode.OK, resume(screen(rollout())))
    }

    @Test
    fun `what happens between two quick check-ins does not count`() = test {
        val stop = Stop(devices = 10, signals = mapOf("load-failed" to 1.5))
        connect(Plan(listOf(Step(50, hours = 24), Step(100)), stop))
        val update = publish()
        val (with, without) = (1..60).partition { device(it) == update }
        with.forEach { device(it, "running $update new") }
        time += 1.hours.inWholeMilliseconds
        without.forEach { device(it, "signal - 1 load-failed") }
        with.forEach { device(it, "running $update worked", "signal $update 1 load-failed") }
        time += 5.minutes.inWholeMilliseconds
        with.forEach { device(it, "running $update worked", "signal $update 1 load-failed") }
        pass(0)
        assertEquals(State.RUNNING, rollout().state)
        rollout().signals.single().let { assertEquals(1.0 to 1.0, it.with to it.without) }
    }

    @Test
    fun `it pauses when the app does its job less often than without the update`() = test {
        connect(
            Plan(
                listOf(Step(50, hours = 24), Step(100)),
                Stop(devices = 10, signals = mapOf("checkout-done" to 0.8)),
            )
        )
        device(500)
        val update = publish()
        device(500, "signal - 9999 checkout-done") // it was away, so most of them are from before
        val (with, without) = (1..100).partition { device(it) == update }
        time += 1.hours.inWholeMilliseconds
        without.forEach { device(it, "signal - 4 checkout-done") }
        with.forEach {
            device(it, "running $update new", "signal - 4 checkout-done")
            device(it, "running $update worked")
        }
        pass(0)
        assertEquals(State.RUNNING, rollout().state, "nobody could do anything with it yet")
        time += 1.hours.inWholeMilliseconds
        with.forEach { device(it, "running $update worked", "signal $update 1 checkout-done") }
        pass(0)
        val end = rollout()
        assertEquals(State.PAUSED, end.state)
        assertContains(end.reason.orEmpty(), "“checkout-done” comes 0.")
        val signal = end.signals.single()
        assertEquals(listOf(1.0, 4.0), listOf(signal.with, signal.without))
        time += 1.hours.inWholeMilliseconds
        with.forEach { device(it, "running $update worked", "signal $update 9 checkout-done") }
        assertEquals(listOf(signal), rollout().signals, "nothing counts during a pause")
        act("resume")
        pass(0)
        assertEquals(State.RUNNING, rollout().state, "what has stopped it is known")
        with.forEach { device(it, "running $update worked", "signal $update 1 checkout-done") }
        without.forEach { device(it, "signal - 4 checkout-done") }
        rollout().signals.single().let { assertEquals(null to null, it.with to it.without) }
        assertEquals(State.RUNNING, rollout().state, "these come from the time before")
    }

    @Test
    fun `an app that asks every five minutes is measured too`() = test {
        val stop = Stop(devices = 10, signals = mapOf("checkout-done" to 0.8))
        connect(Plan(listOf(Step(50, hours = 24), Step(100)), stop))
        val update = publish()
        val (with, without) = (1..60).partition { device(it) == update }
        with.forEach { device(it, "running $update new") }
        repeat(6) {
            time += 5.minutes.inWholeMilliseconds
            without.forEach { device(it, "signal - 2 checkout-done") }
            with.forEach { device(it, "running $update worked") }
        }
        pass(0)
        assertEquals(State.PAUSED, rollout().state)
        rollout().signals.single().let { assertEquals(0.0 to 2.0, it.with to it.without) }
    }

    @Test
    fun `many devices check in at the same time`() = test {
        connect(Plan(listOf(Step(100, hours = 24)), Stop(devices = 0)))
        publish()
        (1..200).forEach { device(it) }
        time += 1.hours.inWholeMilliseconds
        val signals = ('a'..'h').map { "signal - 1 $it" }
        coroutineScope {
            for (id in 1..200) launch(Dispatchers.IO) {
                device(id, *(if (id % 2 == 0) signals else signals.reversed()).toTypedArray())
            }
        }
        assertEquals(List(8) { 1.0 }, rollout().signals.map { it.without })
    }

    @Test
    fun `a small app keeps the update before while a newer one begins`() = test {
        connect(Plan(listOf(Step(1, hours = 1), Step(100, hours = 1)), Stop(devices = 20)))
        val first = publish()
        act("continue")
        (1..12).forEach { device(it, "running $first worked") }
        pass(1)
        assertEquals(State.RUNNING, rollout().state, "only 12 have it")
        val second = publish()
        assertEquals(setOf<Long?>(first), (101..110).map { device(it) }.toSet() - second)
    }

    @Test
    fun `what had to stop is not done because a newer one comes`() = test {
        val stop = Stop(devices = 2, signals = mapOf("checkout-failed" to 1.5))
        connect(Plan(listOf(Step(50, hours = 1), Step(100, hours = 1)), stop))
        val first = publish()
        val (with, without) = (1..40).partition { device(it) == first }
        with.forEach { device(it, "running $first new") }
        pass(1)
        assertEquals(1, rollout().step)
        time += 2.hours.inWholeMilliseconds
        without.forEach { device(it) }
        with.forEach { device(it, "running $first worked", "signal $first 9 checkout-failed") }
        publish() // before the server has looked at it again
        val old = ask<App>("GET", "/apps/shop").rollouts.last()
        assertEquals(State.REPLACED, old.state)
    }

    @Test
    fun `it pauses when something happens only with the update`() = test {
        val stop = Stop(devices = 2, signals = mapOf("checkout-failed" to 1.5))
        connect(Plan(listOf(Step(50, hours = 24), Step(100, approval = true)), stop))
        val update = publish()
        val (with, without) = (1..40).partition { device(it) == update }
        with.forEach { device(it, "running $update new") }
        pass(0)
        assertEquals(State.RUNNING, rollout().state, "without a check-in nothing is measured")
        time += 1.hours.inWholeMilliseconds
        without.forEach { device(it) }
        pass(24)
        assertEquals(State.WAITING, rollout().state)
        with.forEach { device(it, "running $update worked", "signal $update 9 checkout-failed") }
        pass(0)
        assertEquals(State.PAUSED, rollout().state, "also while it waits for people")
        assertContains(rollout().reason.orEmpty(), "never without it")
    }

    @Test
    fun `one rollout is for many builds, and a newer one takes its place`() = test {
        connect()
        val first = publish(BUILD, OTHER)
        assertEquals(first, device(1))
        assertEquals(first, device(2, build = OTHER))
        assertNull(device(3, build = "00112233445566cc"))
        assertEquals(2, rollout().builds.size)
        val second = publish(BUILD)
        assertEquals(second, device(1, "running $first worked"))
        assertEquals(second, device(4))
        val old: Rollout = ask<App>("GET", "/apps/shop").rollouts.last()
        assertEquals(State.REPLACED, old.state)
        assertEquals(HttpStatusCode.Conflict, send("POST", "/rollouts/${old.id}/undo").status)
        act("undo")
        assertEquals(second + 1 or SignedUpdate.BACK, device(4, "running $second worked"))
    }

    @Test
    fun `only updates with the right signature are taken`() = test {
        connect()
        val good = signed(BUILD, 5)
        val bad = good.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        suspend fun refused(vararg files: ByteArray): String =
            publish(files.toList())
                .also { assertEquals(HttpStatusCode.BadRequest, it.status) }
                .bodyAsText()
        refused(bad)
        assertContains(refused(signed(BUILD, 5), signed(OTHER, 6)), "signed together")
        assertContains(refused(good, good), "same build")
        val back = signed(BUILD, 6L or SignedUpdate.BACK)
        assertContains(refused(good, signed(OTHER, 6L or SignedUpdate.BACK)), "does not belong")
        // it could be taken back for one build, and not for the other
        assertContains(refused(good, signed(OTHER, 5), back), "one file to go back")
        assertContains(refused(good, back, back), "one file to go back")
        assertEquals(HttpStatusCode.OK, publish(listOf(good)).status)
        assertContains(refused(good), "newer")
        assertContains(send("POST", "/rollouts/${rollout().id}/undo").bodyAsText(), "--no-undo")
    }

    @Test
    fun `a withdrawal reaches everybody at once, whatever the plan says`() = test {
        connect(Plan(listOf(Step(1, approval = true), Step(100)), Stop(devices = 0)))
        publish(BUILD, OTHER)
        act("resume")
        number += 10
        withdraw()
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
        val refused = publish(listOf(signed(typo, number)), to = "withdrawals")
        assertContains(refused.bodyAsText(), "typo")
        assertEquals(State.RUNNING, rollout().state)
        assertEquals(update, device(1))
        // an app of it that has never got an update can lose the first key, too
        device(2, build = typo)
        withdraw(typo)
        assertEquals(number, device(2, build = typo))
    }

    @Test
    fun `what is no check-in changes nothing`() = test {
        connect()
        assertEquals("check-in 1", get("/shop/$BUILD/latest").bodyAsText())
        for (body in
            listOf(
                "",
                "check-in 2",
                "check-in 1",
                "check-in 1\nid Jane",
                "check-in 1\nid ${"0".repeat(32)}\n" + "x".repeat(40_000),
            )) assertEquals(
            HttpStatusCode.BadRequest,
            post("/shop/$BUILD/check-in", body).status,
            body.take(40),
        )
        assertEquals(
            HttpStatusCode.NotFound,
            post("/other/$BUILD/check-in", "check-in 1\nid ${"0".repeat(32)}").status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            post("/shop/nothing/check-in", "check-in 1\nid ${"0".repeat(32)}").status,
        )
        assertEquals(0, ask<App>("GET", "/apps/shop").devices)
    }

    @Test
    fun `a plan changes while it runs, but not for devices that are already in it`() = test {
        connect(Plan(listOf(Step(10), Step(100)), Stop(devices = 0)))
        publish()
        suspend fun change(plan: Plan) =
            send("PUT", "/rollouts/${rollout().id}/plan", Json.encodeToString(plan)).status
        assertEquals(
            HttpStatusCode.OK,
            change(Plan(listOf(Step(10, hours = 1), Step(20), Step(100)), Stop(devices = 0))),
        )
        assertEquals(HttpStatusCode.Conflict, change(Plan(listOf(Step(5), Step(100)))))
        assertEquals(HttpStatusCode.BadRequest, change(Plan(listOf(Step(10)))))
        pass(1)
        assertEquals(1, rollout().step)
    }
}
