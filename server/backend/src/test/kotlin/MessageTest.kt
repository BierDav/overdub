package at.quickme.overdub.server

import at.quickme.overdub.console.App
import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Name
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.State
import at.quickme.overdub.console.Step
import at.quickme.overdub.console.Stop
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

private const val PUBLIC = "93.184.215.14"

/** Who hears that a rollout needs somebody, and where a message may go. */
internal class MessageTest : TestServer() {
    private suspend fun Server.save(address: String?) =
        ask<App>("GET", "/apps/shop").let {
            val settings = AppSettings(it.name, it.publicKey, it.plan, hook = address)
            send("PUT", "/apps/shop", Json.encodeToString(settings))
        }

    private suspend fun Server.begin(plan: Plan = everybody, address: String = hook.address): Long {
        connect(plan)
        assertEquals(HttpStatusCode.OK, save(address).status)
        return publish()
    }

    private suspend fun Server.crash(update: Long, devices: IntRange = 1..3) {
        devices.forEach { device(it) }
        devices.forEach { device(it, "failed $update") }
        assertEquals(State.PAUSED, rollout().state)
    }

    private suspend fun wait(minutes: Int) {
        time += minutes.minutes.inWholeMilliseconds
        messages.send()
    }

    @Test
    fun `whoever has to know hears once that a rollout has paused by itself`() = test {
        val update = begin()
        messages.send()
        assertEquals(0, hook.paths.size)
        crash(update)
        pass(0)
        coroutineScope { repeat(3) { launch(Dispatchers.IO) { messages.send() } } }
        wait(600)
        assertEquals(1, hook.got.size)
        val rollout = rollout()
        val link = "https://overdub.test/#/rollouts/${rollout.id}"
        val reason = "3 devices went back, 100 % of those that ran it."
        val message = hook.got.single().mapValues { hook.all(it.key).single() }
        val expected =
            mapOf(
                "text" to "“Fix” of Shop has paused by itself. $reason $link",
                "event" to "paused",
                "app" to "shop",
                "rollout" to rollout.id,
                "title" to "Fix",
                "reason" to reason,
                "link" to link,
            )
        assertEquals(expected, message - "id")
        assertNull(rollout.undelivered)

        act("resume")
        crash(update, 4..6)
        messages.send()
        assertEquals(2, hook.all("id").toSet().size, "it has paused again")
    }

    @Test
    fun `nobody hears what people do themselves`() = test {
        begin()
        for (action in listOf("pause", "resume", "undo")) act(action)
        messages.send()
        assertEquals(0, hook.paths.size)
    }

    @Test
    fun `a step that waits for approval says so once`() = test {
        val steps = listOf(Step(50, approval = true), Step(100, approval = true))
        begin(Plan(steps, Stop(devices = 0)))
        messages.send()
        assertEquals(listOf<String?>("The first step needs your approval."), hook.all("reason"))
        act("resume")
        repeat(3) { pass(24) }
        assertEquals(State.WAITING, rollout().state)
        messages.send()
        assertEquals(listOf<String?>("waiting", "waiting"), hook.all("event"))
        assertContains(
            hook.all("text").last().orEmpty(),
            "“Fix” of Shop waits for you. The next step needs your approval. https://overdub.test/#/",
        )
        act("continue")
        messages.send()
        assertEquals(2, hook.got.size)
    }

    @Test
    fun `it is sent again when the other side was down`() = test {
        val update = begin()
        hook.status = 503
        crash(update)
        messages.send()
        assertEquals(
            "The other side answered with 503. It is sent again later.",
            rollout().undelivered,
        )
        messages.send()
        assertEquals(1, hook.paths.size, "not at once")
        hook.status = 200
        wait(1)
        assertEquals(listOf(2, 1), listOf(hook.paths.size, hook.got.size))
        assertNull(rollout().undelivered)
        wait(600)
        assertEquals(1, hook.got.size)
    }

    @Test
    fun `it gives up in the end, and the console says so until there is another address`() = test {
        val update = begin()
        hook.close()
        crash(update)
        repeat(6) {
            assertTrue(it == 0 || "sent again" in rollout().undelivered.orEmpty())
            wait(240)
        }
        assertEquals("The other side does not answer.", rollout().undelivered)
        val left = db.use { count("SELECT count(*) FROM messages WHERE next_at IS NOT NULL") }
        assertEquals(0, left)
        save("${hook.origin}/other")
        assertNull(rollout().undelivered)
    }

    @Test
    fun `a message survives when the server stops, also in the middle`() = test {
        val update = begin()
        crash(update)
        names["localhost"] = { throw AssertionError("the server stops here") }
        assertFailsWith<AssertionError> { messages.send() }
        names.clear()
        val db = Database(url)
        val restarted = messages(db)
        time += 1.minutes.inWholeMilliseconds
        restarted.send()
        assertEquals(1, hook.got.size)
        restarted.send()
        db.close()
        wait(600)
        assertEquals(1, hook.got.size)
    }

    @Test
    fun `no device waits for the other side`() = test {
        val update = begin()
        crash(update)
        val arrived = CountDownLatch(1)
        val answer = CountDownLatch(1)
        hook.before = {
            arrived.countDown()
            answer.await()
        }
        coroutineScope {
            val sending = async(Dispatchers.IO) { messages.send() }
            arrived.await()
            try {
                device(7)
                pass(0)
                assertTrue(sending.isActive)
            } finally {
                answer.countDown()
            }
        }
        // a device that had to wait would have waited until the request has given up
        assertNull(rollout().undelivered)
        assertEquals(1, hook.got.size)
    }

    @Test
    fun `a broken answer does not stop the messages of others`() = test {
        begin()
        db.use {
            val rollout = query("SELECT * FROM rollouts", row = ::Row).single()
            for (reason in listOf("one", "two")) tell(rollout, Messages.PAUSED, reason, time)
        }
        // no HTTP client expects such a number
        hook.before = { hook.status = if (hook.paths.size == 1) -12 else 200 }
        messages.send()
        assertEquals(listOf(2, 1), listOf(hook.paths.size, hook.got.size))
        val problem = db.use {
            query("SELECT problem FROM messages WHERE next_at IS NOT NULL") { it.getString(1) }
        }
        assertEquals(listOf("The other side gave an answer that makes no sense."), problem)
        wait(600)
        wait(600)
        assertEquals(setOf<String?>("one", "two"), hook.all("reason").toSet())
        assertEquals(2, hook.got.size)
    }

    @Test
    fun `no device waits for people who try out an address that hangs`() = test {
        val update = begin()
        val asked = AtomicInteger()
        val answer = CountDownLatch(1)
        names["localhost"] = {
            asked.incrementAndGet()
            answer.await()
            "127.0.0.1"
        }
        coroutineScope {
            // more than there are threads for the database
            repeat(80) { launch { send("POST", "/apps/shop/message") } }
            try {
                withContext(Dispatchers.Default) {
                    withTimeout(20.seconds) { while (asked.get() == 0) delay(10) }
                    delay(500)
                    assertEquals(update, withTimeoutOrNull(10.seconds) { device(1) })
                }
            } finally {
                answer.countDown()
            }
        }
    }

    @Test
    fun `nobody hears of something that somebody has dealt with`() = test {
        val update = begin()
        hook.status = 503
        crash(update)
        messages.send()
        act("undo")
        assertNull(rollout().undelivered)
        hook.status = 200
        wait(600)
        assertEquals(0, hook.got.size)
    }

    @Test
    fun `only the last thing that has happened is said`() = test {
        val steps = listOf(Step(50, hours = 1), Step(100, approval = true))
        val update = begin(Plan(steps, Stop(devices = 0)))
        val with = (1..40).filter { device(it) == update }.take(3)
        pass(1)
        assertEquals(State.WAITING, rollout().state)
        with.forEach { device(it, "failed $update") }
        assertEquals(State.PAUSED, rollout().state)
        messages.send()
        assertEquals(listOf<String?>("paused"), hook.all("event"))
    }

    @Test
    fun `an address leads only to the public internet`() = test {
        connect()
        names["chat.test"] = { PUBLIC }
        names["router.test"] = { "192.168.1.1" }
        for (address in
            listOf(
                "http://chat.test/x",
                "ftp://chat.test",
                "chat.test/x",
                "https://",
                "file:///x",
            )) {
            val answer = save(address)
            assertEquals(HttpStatusCode.BadRequest, answer.status, address)
            assertContains(answer.bodyAsText(), "begin with https://")
        }
        for (host in
            listOf(
                "localhost",
                "router.test",
                "127.0.0.1",
                "2130706433",
                "0.0.0.0",
                "10.1.2.3",
                "100.64.0.1",
                "169.254.169.254",
                "172.20.0.1",
                "192.168.0.1",
                "255.255.255.255",
                "[::]",
                "[::1]",
                "[::ffff:10.0.0.1]",
                "[64:ff9b::a00:1]",
                "[fd00::1]",
                "[fe80::1]",
                "[2002:a00:1::1]",
            )) {
            val answer = save("https://$host/x")
            assertEquals(HttpStatusCode.BadRequest, answer.status, host)
            assertContains(answer.bodyAsText(), "not in the public internet")
        }
        assertEquals("", ask<App>("GET", "/apps/shop").hook)
        for (host in listOf("chat.test", PUBLIC, "[2606:4700::1]")) assertEquals(
            HttpStatusCode.OK,
            save("https://$host/x").status,
            host,
        )
        // only what the owner has allowed, and not all of that computer
        assertEquals(HttpStatusCode.OK, save(hook.address).status)
        assertEquals(HttpStatusCode.BadRequest, save("http://localhost:1/x").status)
    }

    @Test
    fun `a name that leads elsewhere after the check does not help`() = test {
        connect()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { inside ->
            inside.soTimeout = 200
            // once when it is saved, and once more before it is sent
            for (checks in 1..2) {
                var asked = 0
                val name = "chat$checks.test"
                names[name] = { if (asked++ < checks) PUBLIC else "127.0.0.1" }
                assertEquals(
                    HttpStatusCode.OK,
                    save("https://$name:${inside.localPort}/x").status,
                )
                assertEquals(HttpStatusCode.BadRequest, send("POST", "/apps/shop/message").status)
                assertFailsWith<SocketTimeoutException>("$checks") { inside.accept() }
                assertEquals(checks + 1, asked)
            }
        }
    }

    @Test
    fun `a test message says whether it has arrived, and follows no redirect`() = test {
        connect()
        suspend fun answer() = send("POST", "/apps/shop/message").bodyAsText()
        assertContains(answer(), "Enter an address first")
        save(hook.address)
        assertEquals("", answer())
        assertEquals(listOf<String?>("test"), hook.all("event"))
        assertContains(hook.all("text").single().orEmpty(), "a test of Overdub")
        for (status in listOf(302, 307, 308, 404)) {
            hook.status = status
            assertContains(answer(), "The other side answered with $status.")
        }
        assertEquals(setOf("/hooks/T0P-S3CRET"), hook.paths.toSet())
        assertEquals(5, hook.paths.size)
    }

    @Test
    fun `only those who manage the app see the address`() = test {
        val update = begin()
        hook.status = 500
        crash(update)
        messages.send()
        val id = rollout().id
        assertEquals(hook.address, ask<App>("GET", "/apps/shop").hook)
        val token = ask<Name>("POST", "/apps/shop/tokens", """{"name": "CI"}""").name
        val seen = buildList {
            for (path in listOf("/apps", "/rollouts/$id", "/repositories")) add(send("GET", path))
            add(publish(listOf(signed(BUILD, number + 10)), token))
            add(send("POST", "/apps/shop/message"))
            signIn("joe")
            for (path in listOf("/apps", "/apps/shop", "/rollouts/$id", "/repositories")) add(
                send("GET", path)
            )
            add(send("POST", "/apps/shop/message"))
            assertEquals(HttpStatusCode.NotFound, last().status)
            session = ""
            add(send("GET", "/apps/shop"))
            add(send("POST", "/apps/shop/message"))
            assertEquals(HttpStatusCode.Unauthorized, last().status)
        }
        for (answer in seen) assertTrue(
            "S3CRET" !in answer.bodyAsText(),
            "${answer.call.request.url}",
        )
    }

    @Test
    fun `the address stays when something else is saved, and goes when it is emptied`() = test {
        val update = begin()
        crash(update)
        // what a console sends that does not know messages
        assertEquals(HttpStatusCode.OK, save(null).status)
        assertEquals(hook.address, ask<App>("GET", "/apps/shop").hook)
        names["chat.test"] = { PUBLIC }
        assertEquals(HttpStatusCode.OK, save("https://chat.test/x").status)
        names["chat.test"] = { throw UnknownHostException() }
        assertEquals(HttpStatusCode.OK, save("https://chat.test/x").status, "it is not another one")
        assertEquals(HttpStatusCode.OK, save(" ").status)
        assertEquals("", ask<App>("GET", "/apps/shop").hook)
        save(hook.address)
        wait(600)
        assertEquals(0, hook.paths.size, "what was for the old address is over")
    }
}
