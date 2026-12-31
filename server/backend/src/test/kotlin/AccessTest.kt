package at.quickme.overdub.server

import at.quickme.overdub.console.App
import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Name
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/** Who may do what, and with which app. */
internal class AccessTest : TestServer() {
    @Test
    fun `nothing of a disconnected app is left`() = test {
        connect()
        val update = publish()
        device(1, "failed $update", "crash $update", "trace")
        val token = ask<Name>("POST", "/apps/shop/tokens", """{"name": "old"}""").name
        assertEquals(HttpStatusCode.NoContent, send("DELETE", "/apps/shop").status)
        val app = connect()
        assertEquals("shop", app.id)
        assertEquals(listOf(0, 0, 0), listOf(app.devices, app.rollouts.size, app.tokens.size))
        assertEquals(HttpStatusCode.Unauthorized, publish(listOf(signed(BUILD, 9)), token).status)
    }

    /** PostgreSQL does not show it to others until it is there. */
    @Test
    fun `a token that somebody is making is revoked with all others`() = test {
        connect()
        token()
        coroutineScope {
            val isMade = CompletableDeferred<Unit>()
            launch {
                db.use {
                    run("UPDATE apps SET id = id WHERE id = 'shop'")
                    addToken("shop", "stolen", time, tracksOnly = true) { null }
                    isMade.complete(Unit)
                    Thread.sleep(500)
                }
            }
            isMade.await()
            assertEquals(HttpStatusCode.NoContent, send("DELETE", "/apps/shop/tokens").status)
        }
        assertEquals(emptyList(), ask<App>("GET", "/apps/shop").tokens)
    }

    @Test
    fun `when GitHub does not answer, nobody is told that the app does not exist`() = test {
        connect()
        time += 1.hours.inWholeMilliseconds
        isDown = true
        val answer = send("GET", "/apps/shop")
        assertEquals(HttpStatusCode.ServiceUnavailable, answer.status)
        assertContains(answer.bodyAsText(), "github.com does not answer")
        isDown = false
        assertEquals("shop", ask<App>("GET", "/apps/shop").id, "a failure is not remembered")
    }

    @Test
    fun `whoever can push to the repository manages the app, and nobody else sees it`() = test {
        val app = connect()
        assertEquals("shop", app.id)
        assertEquals(listOf("1.4"), app.releases.map { it.name })
        assertEquals(BUILD, app.releases.single().build)
        publish()
        val id = rollout().id
        assertContains(send("GET", "/repositories").bodyAsText(), "\"app\":\"shop\"")
        for (id in listOf("cafe-menu", "cafe-menu-2")) assertEquals(
            id,
            ask<App>("POST", "/apps", Json.encodeToString(AppSettings("Café menu!", "", everybody)))
                .id,
        )
        send("DELETE", "/apps/cafe-menu")
        send("DELETE", "/apps/cafe-menu-2")

        signIn("joe")
        assertEquals("[]", send("GET", "/apps").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, send("GET", "/apps/shop").status)
        assertEquals(HttpStatusCode.NotFound, send("DELETE", "/apps/shop").status)
        assertEquals(
            HttpStatusCode.NotFound,
            send("POST", "/apps/shop/tokens", """{"name": "x"}""").status,
        )
        assertEquals(HttpStatusCode.NotFound, send("POST", "/rollouts/$id/undo").status)
        assertEquals(HttpStatusCode.NotFound, send("GET", "/rollouts/$id").status)
        val settings = Json.encodeToString(AppSettings("Mine", publicKey, everybody, REPOSITORY))
        assertEquals(HttpStatusCode.Forbidden, send("POST", "/apps", settings).status)

        session = ""
        assertEquals(HttpStatusCode.Unauthorized, send("GET", "/apps").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            send("POST", "/auth/token", """{"name": "wrong"}""").status,
        )
        session =
            send("POST", "/auth/token", """{"name": "admin-token"}""")
                .headers["Set-Cookie"]
                .orEmpty()
                .substringBefore(';')
        assertEquals(1, ask<List<App>>("GET", "/apps").size)
        assertEquals(HttpStatusCode.NoContent, send("POST", "/auth/logout").status)
        assertEquals(HttpStatusCode.Unauthorized, send("GET", "/apps").status)
    }

    @Test
    fun `whoever connected an app and leaves the repository loses it`() = test {
        connect()
        pusher = "joe"
        signIn("joe")
        assertEquals("shop", ask<App>("GET", "/apps/shop").id)
        signIn("jane")
        assertEquals(1, ask<List<App>>("GET", "/apps").size, "GitHub was asked a moment ago")
        time += 1.hours.inWholeMilliseconds
        assertEquals("[]", send("GET", "/apps").bodyAsText())
    }

    @Test
    fun `an app stays in the list after its repository got another name`() = test {
        connect()
        db.use { run("UPDATE apps SET repository = 'github.com/jane/old-name'") }
        pusher = "joe"
        signIn("joe")
        assertEquals("shop", ask<List<App>>("GET", "/apps").single().id)
    }

    /** The console asks every few seconds. */
    @Test
    fun `while Gitea does not answer, GitHub is not asked again and again`() = test {
        linked = listOf("github", "gitea")
        connect()
        val before = asked
        repeat(20) { assertEquals(1, ask<List<App>>("GET", "/apps").size) }
        assertTrue(asked - before < 10, "it was asked ${asked - before} times")
    }

    @Test
    fun `whoever loses the repository sees the app for five more minutes at most`() = test {
        connect()
        ask<App>("GET", "/apps/shop")
        pusher = "joe"
        time += 290.seconds.inWholeMilliseconds
        assertEquals(1, ask<List<App>>("GET", "/apps").size, "GitHub was asked a moment ago")
        time += 290.seconds.inWholeMilliseconds
        assertEquals("[]", send("GET", "/apps").bodyAsText())
    }

    /** Mallory connects others all the time, or GitHub answers with an error. */
    @Test
    fun `nobody uses up the requests of others`() = test {
        connect()
        db.use {
            run(
                """WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 400)
                INSERT INTO apps (id, name, public_key, plan, repository, created_by, created_at)
                SELECT 'm' || i, 'A', public_key, plan, 'github.com/' || CASE WHEN i % 2 = 0 THEN 'a' ELSE 'down' END || '/' || i,
                'mallory', i FROM n, apps WHERE id = 'shop'"""
            )
        }
        val before = asked
        repeat(10) {
            assertEquals(1, ask<List<App>>("GET", "/apps").size)
            db.use {
                run(
                    "DELETE FROM apps WHERE created_by = 'mallory' AND created_at <= ?",
                    20L * (it + 1),
                )
            }
        }
        assertTrue(asked - before < 30, "GitHub was asked ${asked - before} times")
    }

    /** Whoever the server lets in can connect as many as they like. */
    @Test
    fun `nobody hides the apps of others behind their own`() = test {
        connect()
        for ((owner, repository) in listOf("mallory" to "NULL", "eve" to "'github.com/a/' || i")) db
            .use {
                run(
                    """WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 6000)
                INSERT INTO apps (id, name, public_key, plan, repository, created_by, created_at)
                SELECT '$owner' || i, 'A', public_key, plan, $repository, '$owner', i FROM n, apps WHERE id = 'shop'"""
                )
            }
        time += 1.hours.inWholeMilliseconds
        signIn("jane")
        val before = asked
        assertEquals(listOf("shop"), ask<List<App>>("GET", "/apps").map { it.id })
        // about 20 names of others, because one can be the old name of a repository
        assertTrue(asked - before < 30, "GitHub was asked ${asked - before} times")
        val after = asked
        ask<List<App>>("GET", "/apps")
        assertEquals(after, asked, "the answers are known for some minutes")
        time += 1.hours.inWholeMilliseconds
        isDown = true
        assertEquals(HttpStatusCode.ServiceUnavailable, send("GET", "/apps").status)
        isDown = false
        time += 2.minutes.inWholeMilliseconds
        assertEquals(1, ask<List<App>>("GET", "/apps").size, "a failure counts for a minute")
    }

    @Test
    fun `a sign-in that somebody else began does not work`() = test {
        val answer = get("/api/auth/callback?code=jane&state=made-up")
        assertTrue(answer.headers.getAll("Set-Cookie").orEmpty().none { "overdub_session=" in it })
        assertEquals("", session)
    }

    @Test
    fun `GitHub Actions publishes for its own repository without a token`() = test {
        connect()
        val file = listOf(signed(BUILD, 5))
        assertEquals(HttpStatusCode.Forbidden, publish(file, job("joe/shop")).status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            publish(file, job("jane/shop", audience = "https://other.test")).status,
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            publish(file, job("jane/shop", until = 1_000)).status,
        )
        assertEquals(HttpStatusCode.Unauthorized, publish(file, "overdub_wrong").status)
        assertEquals(HttpStatusCode.Unauthorized, publish(file, "nonsense").status)
        assertEquals(HttpStatusCode.OK, publish(file, job("jane/shop")).status)
        assertEquals("GitHub Actions", rollout().createdBy)
    }
}
