package at.quickme.overdub.server

import at.quickme.overdub.console.App
import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Name
import at.quickme.overdub.console.RemovedKeys
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlinx.serialization.json.Json

/** The server keeps files that it cannot open, so all it can do is not to lose them. */
internal class KeyCopiesTest : TestServer() {
    private fun copy(content: String = "FIRST", key: String = publicKey) =
        """
        overdub keys 1
        # Send your code to me
        key 1
        public $key
        checksum AAAA
        -----BEGIN ENCRYPTED PRIVATE KEY-----
        $content
        -----END ENCRYPTED PRIVATE KEY-----
        """
            .trimIndent()

    private suspend fun Server.keep(text: String, token: String? = null): HttpResponse =
        post("/shop/keys", text, "Authorization" to "Bearer ${token ?: token()}")

    private suspend fun Server.kept(): String =
        get("/shop/keys", "Authorization" to "Bearer ${token()}").bodyAsText()

    @Test
    fun `a copy is stored, and never changed`() = test {
        connect()
        assertEquals(emptyList(), ask<App>("GET", "/apps/shop").keys)
        assertEquals(HttpStatusCode.OK, keep(copy()).status)
        time += 1.days.inWholeMilliseconds
        assertEquals(HttpStatusCode.OK, keep(copy("BBBB")).status)
        assertEquals(HttpStatusCode.OK, keep(copy("BBBB")).status, "it is there already")
        val shown = ask<App>("GET", "/apps/shop").keys
        assertEquals(2, shown.size)
        assertTrue(shown[0].createdAt > shown[1].createdAt)
        assertEquals(listOf(publicKey), shown[0].publicKeys)
        assertEquals("CI", shown[0].who)
        val file = kept()
        assertTrue(file.indexOf("BBBB") in 0..<file.indexOf("FIRST"), file)
        // what a thief writes for the owner to read does not come back
        assertFalse("Send your code" in file)
        // the console gives the same file to whoever has no token any more
        send("DELETE", "/apps/shop/tokens")
        val download = send("GET", "/apps/shop/keys")
        assertEquals(file, download.bodyAsText())
        assertContains(download.headers["Content-Disposition"].orEmpty(), "overdub.keys")
        val claims = get("/shop/keys/claims", "Authorization" to "Bearer ${token()}").bodyAsText()
        assertEquals(listOf("app $publicKey", "copy $publicKey", "copy $publicKey"), claims.lines())
    }

    @Test
    fun `only a file with encrypted keys is taken`() = test {
        connect()
        val open = "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----"
        assertContains(keep(open).bodyAsText(), "not encrypted")
        for (wrong in
            listOf(
                "",
                "hello",
                copy() + "\n" + copy(),
                copy().replace("keys 1", "keys 9"),
                copy() + "\nGo to https://example.com",
                copy("A\u001b[2J"),
                copy().substringBefore("-----BEGIN"),
            )) assertEquals(HttpStatusCode.BadRequest, keep(wrong).status, wrong)
        assertEquals(HttpStatusCode.PayloadTooLarge, keep(copy("A\n".repeat(9_000))).status)
        assertEquals(HttpStatusCode.NotFound, send("GET", "/apps/shop/keys").status)
    }

    /** The thief has a token for Main, and the owner is signed in. */
    @Test
    fun `a stolen token leaves room for the owner and deletes nothing`() = test {
        connect()
        keep(copy("OWNER"))
        val token = token()
        for (i in 1..19) assertEquals(HttpStatusCode.OK, keep(copy("JUNK$i"), token).status)
        assertContains(keep(copy("JUNK20"), token).bodyAsText(), "Sign in to the console")
        val own = Json.encodeToString(Name(copy("SECOND")))
        assertEquals(HttpStatusCode.NoContent, send("POST", "/apps/shop/keys", own).status)
        val file = kept()
        assertContains(file, "OWNER")
        assertContains(file, "SECOND")
        for (method in listOf("DELETE", "PUT", "PATCH")) assertTrue(
            send(method, "/apps/shop/keys").status in
                listOf(HttpStatusCode.MethodNotAllowed, HttpStatusCode.NotFound)
        )
    }

    @Test
    fun `nobody else gets them`() = test {
        connect()
        keep(copy())
        val none = HttpStatusCode.Unauthorized
        assertEquals(none, get("/shop/keys").status)
        assertEquals(none, get("/shop/keys", "Authorization" to "Bearer overdub_x").status)
        // one that only builds branches, and a job of the repository, which any branch can write
        val tracks = db.use { addToken("shop", "Laptop", time, tracksOnly = true) }
        for (path in listOf("/shop/keys", "/shop/keys/claims")) assertEquals(
            HttpStatusCode.Forbidden,
            get(path, "Authorization" to "Bearer $tracks").status,
        )
        assertEquals(HttpStatusCode.Forbidden, keep(copy("CCCC"), tracks).status)
        val job = "Bearer ${job()}"
        assertEquals(HttpStatusCode.Forbidden, get("/shop/keys", "Authorization" to job).status)
        assertEquals(HttpStatusCode.OK, get("/shop/keys/claims", "Authorization" to job).status)
        signIn("mallory")
        assertEquals(HttpStatusCode.NotFound, send("GET", "/apps/shop/keys").status)
        val more = Json.encodeToString(Name(copy("DDDD")))
        assertEquals(HttpStatusCode.NotFound, send("POST", "/apps/shop/keys", more).status)
        session = ""
        assertEquals(none, send("GET", "/apps/shop/keys").status)
        assertEquals(none, send("GET", "/removed-keys").status)
    }

    @Test
    fun `the copies outlive the app for 30 days, and only for its people`() = test {
        connect()
        keep(copy("FIRST"))
        send("DELETE", "/apps/shop")
        // the same name is no right to them
        signIn("mallory")
        val mine = AppSettings("Shop", publicKey)
        assertEquals("shop", ask<App>("POST", "/apps", Json.encodeToString(mine)).id)
        assertEquals(emptyList(), ask<App>("GET", "/apps/shop").keys)
        keep(copy("OTHER"))
        assertEquals(emptyList(), ask<List<RemovedKeys>>("GET", "/removed-keys"))
        send("DELETE", "/apps/shop")
        val other = ask<List<RemovedKeys>>("GET", "/removed-keys").single()

        signIn("jane")
        val left = ask<List<RemovedKeys>>("GET", "/removed-keys").single()
        assertEquals("Shop", left.app)
        assertContains(left.removedBy, "ane")
        val file = send("GET", "/removed-keys/${left.id}").bodyAsText()
        assertContains(file, "FIRST")
        assertFalse("OTHER" in file)
        assertEquals(HttpStatusCode.NotFound, send("GET", "/removed-keys/${other.id}").status)

        pass(24 * 29)
        signIn("jane")
        assertEquals(1, ask<List<RemovedKeys>>("GET", "/removed-keys").size)
        pass(24 * 2)
        assertEquals(emptyList(), ask<List<RemovedKeys>>("GET", "/removed-keys"))
        assertEquals(0, db.use { count("SELECT count(*) FROM key_copies") })
    }

    /** Whoever the server lets in can connect apps, and Jane may want to hide what she has done. */
    @Test
    fun `nobody hides the copies of others behind their own`() = test {
        connect()
        keep(copy())
        send("DELETE", "/apps/shop")
        time += 1.days.inWholeMilliseconds
        pusher = "bob"
        signIn("bob")
        val left = ask<List<RemovedKeys>>("GET", "/removed-keys").single()
        suspend fun junk(
            name: String,
            amount: Int,
            repository: String,
            owner: String,
            isLater: Boolean = false,
        ) = db.use {
            run(
                """WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < $amount)
                INSERT INTO key_copies (id, app_id, app_name, app_since, repository, owner, content, who,
                by_token, created_at, removed_at, removed_by)
                SELECT '$name' || i, '$name' || i, 'Junk', app_since + ${if (isLater) 1 else -1} * i, $repository, $owner, content, who,
                0, i, ?, 'x' FROM n, key_copies WHERE id = ?""",
                time,
                left.id,
            )
        }
        junk("own", 100_001, "NULL", "'mallory'")
        junk("other", 1_500, "'github.com/a/' || i", "'mallory'")
        val before = asked
        assertEquals(listOf(left), ask<List<RemovedKeys>>("GET", "/removed-keys"))
        // about 20 names of others, because one can be the old name of a repository
        assertTrue(asked - before < 30, "GitHub was asked ${asked - before} times")
        val after = asked
        ask<List<RemovedKeys>>("GET", "/removed-keys")
        assertEquals(after, asked, "the answers are known for some minutes")
        junk("same", 1_100, "repository", "owner", isLater = true)
        assertContains(ask<List<RemovedKeys>>("GET", "/removed-keys"), left)
        assertContains(send("GET", "/removed-keys/${left.id}").bodyAsText(), "FIRST")
        // for GitHub this is the same repository
        val again = AppSettings("Shop", publicKey, repository = "github.com/jane/shop?1")
        val refused = send("POST", "/apps", Json.encodeToString(again))
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        for (id in listOf("own1", "other1")) assertEquals(
            HttpStatusCode.NotFound,
            send("GET", "/removed-keys/$id").status,
        )
        val admin = send("POST", "/auth/token", """{"name": "admin-token"}""")
        session = admin.headers["Set-Cookie"].orEmpty().substringBefore(';')
        assertContains(ask<List<RemovedKeys>>("GET", "/removed-keys"), left)
    }

    /** It knows nothing of copies, and deletes only the app. */
    @Test
    fun `an earlier server that disconnects an app leaves the copies`() = test {
        connect()
        keep(copy())
        db.use { run("DELETE FROM apps") }
        pass(1)
        assertEquals(1, ask<List<RemovedKeys>>("GET", "/removed-keys").size)
        pass(24 * 29)
        signIn("jane")
        assertEquals(1, ask<List<RemovedKeys>>("GET", "/removed-keys").size)
        pass(24 * 3)
        assertEquals(0, db.use { count("SELECT count(*) FROM key_copies") })
    }
}
