package at.quickme.overdub.server

import at.quickme.overdub.Overdub
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.console.App
import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Name
import at.quickme.overdub.console.NewToken
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Rollout
import at.quickme.overdub.console.Seen
import at.quickme.overdub.console.Step
import at.quickme.overdub.console.Stop
import com.auth0.jwk.Jwk
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.Date
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

internal const val BUILD = "00112233445566aa"
internal const val OTHER = "00112233445566bb"
internal const val REPOSITORY = "github.com/jane/shop"

/** Set it to run all of this against PostgreSQL. Its tables are deleted. */
private val postgres: String? = System.getenv("OVERDUB_TEST_DATABASE")

/** The whole server, with devices and people who use it. Every test gets a new one. */
internal abstract class TestServer {
    var time = 1_800_000_000_000L
    var number = 1_700_000_000_000L
    private var keys = newKeys()
    val publicKey
        get() = Base64.getEncoder().encodeToString(keys.public.encoded.takeLast(65).toByteArray())

    private fun newKeys() =
        KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()

    val hook = Hook()
    val github = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val settings =
        Settings(
            mapOf(
                "OVERDUB_URL" to "https://overdub.test",
                "OVERDUB_ADMIN_TOKEN" to "admin-token",
                "OAUTH_ISSUER" to "https://id.test/oidc",
                "OAUTH_CLIENT_ID" to "overdub",
                "OAUTH_CLIENT_SECRET" to "secret",
                "OVERDUB_INTERNAL_HOOKS" to hook.origin,
                "GITEA_URL" to "https://git.test",
            )
        )
    val url =
        postgres?.let(Settings::jdbc)
            ?: "jdbc:sqlite:${Files.createTempDirectory("overdub-server")}/test.db"
    val db =
        Database(url).also { db ->
            runBlocking {
                db.use {
                    run("DELETE FROM apps")
                    run("DELETE FROM sessions")
                    run("DELETE FROM key_copies")
                }
            }
        }
    val rollouts = Rollouts(db) { time++ }

    val signing = Signing(db, settings)
    val tracks = Tracks(db, rollouts, signing) { time++ }

    /** What the names of others lead to. Numbers and localhost are what they are. */
    val names = mutableMapOf<String, () -> String>()

    /** Another one is the server after it was started again. */
    fun messages(db: Database = this.db) =
        Messages(
            settings,
            db,
            { host -> InetAddress.getAllByName(names[host]?.invoke() ?: host).toList() },
        ) {
            time++
        }

    val messages = messages()

    var pusher = "jane"
    /** How often the server has asked GitHub, which has a limit for each user. */
    @Volatile var asked = 0
    var isDown = false

    /** The accounts that everybody has linked. */
    var linked = listOf("github")

    /** Repositories by the address of the API, the oldest first. Without one, only the shop. */
    val lists = mutableMapOf<String, List<String>>()
    /** Those that contain a release, such as `jane/app-1`. */
    var released = setOf<String>()
    /** A page that does not come, and what was searched for releases. */
    var missingPage = 0
    val searched: MutableList<String> = Collections.synchronizedList(ArrayList())

    /** GitHub and Gitea sort and count in their own ways, and Gitea sorts only a search. */
    private fun MockRequestHandleScope.page(url: Url): HttpResponseData? {
        val list = lists[url.host] ?: return null
        val isSearch = url.encodedPath == "/api/v1/repos/search"
        if (!isSearch && !url.encodedPath.endsWith("/user/repos")) return null
        val asks = url.parameters
        val isSorted =
            if (isSearch) asks["uid"] == "7" && asks["sort"] == "updated" && asks["order"] == "desc"
            else url.host == "api.github.com" && asks["sort"] == "pushed"
        val size = if (isSearch) minOf(asks["limit"]!!.toInt(), 50) else 100
        val pages = (if (isSorted) list.reversed() else list).chunked(size)
        val number = asks["page"]?.toInt() ?: 1
        if (number == missingPage) return respond("", HttpStatusCode.BadGateway)
        val items = pages[number - 1].joinToString(",", "[", "]")
        val link =
            """<https://x.test/?per_page=$size&page=2>; rel="next", <https://x.test/?per_page=$size&page=${pages.size}>; rel="last""""
        return respond(
            if (isSearch) """{"ok": true, "data": $items}""" else items,
            headers = if (pages.size > 1) headersOf("Link", link) else headersOf(),
        )
    }

    /**
     * The provider, GitHub and Gitea. The [pusher] can push to the shop, and others can only read
     * it.
     */
    private val outside =
        HttpClient(
            MockEngine { request ->
                if (request.url.host == "api.github.com") asked++
                page(request.url)?.let {
                    return@MockEngine it
                }
                val path = request.url.encodedPath
                val who =
                    request.headers["Authorization"]
                        .orEmpty()
                        .substringAfterLast(' ')
                        .substringAfter('-')
                val shop =
                    """{"full_name": "jane/shop", "default_branch": "main", "permissions": {"push": ${who == pusher}}}"""
                val answer =
                    when {
                        path.endsWith("openid-configuration") ->
                            """{"authorization_endpoint": "https://id.test/auth", "token_endpoint": "https://id.test/token", "userinfo_endpoint": "https://id.test/me"}"""
                        path == "/token" -> {
                            val form =
                                (request.body as io.ktor.client.request.forms.FormDataContent)
                                    .formData
                            val name = form["code"] ?: form["refresh_token"]?.substringAfter('-')
                            """{"access_token": "id-$name", "refresh_token": "refresh-$name", "expires_in": 3600}"""
                        }
                        path == "/me" ->
                            """{"sub": "$who", "name": "${who.replaceFirstChar(Char::uppercase)}", "identities": {${linked.joinToString { """"$it": {"details": {"rawData": {"login": "$who"}}}""" }}}}"""
                        path.startsWith("/api/my-account/identities/") ->
                            """{"access_token": "git-$who"}"""
                        isDown || path.startsWith("/repos/down/") ->
                            return@MockEngine respond("", HttpStatusCode.BadGateway)
                        path == "/user/repos" -> "[$shop]"
                        // GitHub leads from an old name to the new one
                        path in listOf("/repos/jane/shop", "/repos/jane/old-name") -> shop
                        path.startsWith("/repos/jane/shop/git/trees/") ->
                            """{"tree": [{"path": "README.md"}, {"path": "app/overdub/1.4/android.manifest"}]}"""
                        path == "/repos/jane/shop/contents/app/overdub/1.4/android.manifest" ->
                            "H\t$BUILD\nF\t0\tmain"
                        path == "/api/v1/user" -> """{"id": 7}"""
                        "/git/trees/" in path -> {
                            val name = path.substringAfter("/repos/").substringBefore("/git/")
                            searched += "${request.url.host} $name"
                            val file = if (name in released) "overdub/2.0/ios.manifest" else "a"
                            """{"tree": [{"path": "$file"}]}"""
                        }
                        else -> return@MockEngine respond("no", HttpStatusCode.NotFound)
                    }
                respond(answer)
            }
        )
    val auth = Auth(settings, db, outside) { time++ }
    val apps = Apps(db, Git(auth, outside) { time }, rollouts, messages) { time++ }
    val actions =
        GitHubActions(settings.address) {
            val key = github.public as RSAPublicKey
            fun text(n: java.math.BigInteger) =
                Base64.getUrlEncoder().withoutPadding().encodeToString(n.toByteArray())
            Jwk.fromValues(
                mapOf(
                    "kid" to "1",
                    "kty" to "RSA",
                    "alg" to "RS256",
                    "use" to "sig",
                    "n" to text(key.modulus),
                    "e" to text(key.publicExponent),
                )
            )
        }

    /** What GitHub gives a job of the [repository], also one of a pull request. */
    fun job(
        repository: String = "jane/shop",
        audience: String = settings.address,
        until: Long = System.currentTimeMillis() + 60_000,
    ): String =
        JWT.create()
            .withKeyId("1")
            .withIssuer("https://token.actions.githubusercontent.com")
            .withAudience(audience)
            .withClaim("repository", repository)
            .withExpiresAt(Date(until))
            .sign(Algorithm.RSA256(null, github.private as RSAPrivateKey))

    fun test(action: suspend Server.() -> Unit) = testApplication {
        application { overdub(settings, auth, apps, rollouts, tracks, signing, actions) }
        try {
            Server(this).action()
        } finally {
            hook.close()
            db.close()
        }
    }

    fun signed(
        build: String,
        number: Long,
        payload: ByteArray = Overdub.nothing(build),
    ): ByteArray {
        val signature =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private)
                update(SignedUpdate.signedPart(number, payload))
                sign()
            }
        return SignedUpdate(signature, number, payload).toByteArray()
    }

    inner class Server(private val test: ApplicationTestBuilder) {
        var session = ""

        suspend fun signIn(name: String) {
            val client = test.createClient { followRedirects = false }
            val begin = client.get("/api/auth/login")
            val attempt = begin.headers["Set-Cookie"].orEmpty().substringBefore(';')
            val state =
                begin.headers["Location"].orEmpty().substringAfter("state=").substringBefore('&')
            val end =
                client.get("/api/auth/callback?code=$name&state=$state") {
                    header("Cookie", attempt)
                }
            assertEquals("/", end.headers["Location"])
            session =
                end.headers
                    .getAll("Set-Cookie")
                    .orEmpty()
                    .single { it.startsWith("overdub_session=") }
                    .substringBefore(';')
        }

        suspend fun send(method: String, path: String, body: String? = null) =
            test.client.request("/api$path") {
                this.method = HttpMethod(method)
                header("Cookie", session)
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }

        suspend inline fun <reified T> ask(method: String, path: String, body: String? = null): T {
            val answer = send(method, path, body)
            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
            return Json.decodeFromString(answer.bodyAsText())
        }

        suspend fun connect(plan: Plan = everybody): App {
            signIn("jane")
            return ask(
                "POST",
                "/apps",
                Json.encodeToString(AppSettings("Shop", publicKey, plan, REPOSITORY)),
            )
        }

        /** The owner enters the public key of the backup key. */
        suspend fun newKey(plan: Plan = everybody) {
            keys = newKeys()
            val settings = AppSettings("Shop", publicKey, plan, REPOSITORY)
            ask<App>("PUT", "/apps/shop", Json.encodeToString(settings))
        }

        suspend fun publish(
            files: List<ByteArray>,
            token: String? = null,
            to: String = "rollouts",
            more: String = "",
        ) =
            upload(
                files
                    .map { ByteBuffer.allocate(4).putInt(it.size).array() + it }
                    .fold(ByteBuffer.allocate(4).putInt(files.size).array(), ByteArray::plus),
                token,
                to = to,
                more = more,
            )

        suspend fun token(): String =
            ask<Name>(
                    "POST",
                    "/apps/shop/tokens",
                    Json.encodeToString(NewToken("CI")),
                )
                .name

        /** @param body bytes, or a channel for one that takes its time */
        suspend fun upload(
            body: Any,
            token: String? = null,
            encoding: String? = null,
            to: String = "rollouts",
            more: String = "",
        ) =
            post(
                "/shop/$to?title=Fix$more",
                body,
                "Authorization" to "Bearer ${token ?: token()}",
                "Content-Encoding" to encoding,
            )

        /** @return its number */
        suspend fun publish(vararg builds: String = arrayOf(BUILD)): Long {
            number += 10
            val answer =
                publish(
                    builds.flatMap {
                        listOf(signed(it, number), signed(it, number + 1 or SignedUpdate.BACK))
                    }
                )
            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
            return number
        }

        suspend fun withdraw(build: String = BUILD, more: String = "") {
            val answer = publish(listOf(signed(build, number)), to = "withdrawals", more = more)
            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        }

        suspend fun rollout(): Rollout =
            ask("GET", "/rollouts/" + ask<App>("GET", "/apps/shop").rollouts.first().id)

        suspend fun act(action: String): Rollout =
            rollout().let {
                val seen = Json.encodeToString(Seen(it.step, it.plan, it.stepSince))
                ask("POST", "/rollouts/${it.id}/$action", seen)
            }

        /** @return the file that the device is told to load, empty for none */
        suspend fun checkIn(id: Int, vararg says: String, build: String = BUILD): String {
            val body =
                listOf("check-in 1", "id ${id.toString().padStart(32, '0')}", "platform android") +
                    says
            val answer =
                test.client.post("/shop/$build/check-in") { setBody(body.joinToString("\n")) }
            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
            return answer.bodyAsText()
        }

        /** @return the number of the update that the device gets, null for none */
        suspend fun device(id: Int, vararg says: String, build: String = BUILD): Long? {
            val name =
                checkIn(id, *says, build = build).ifEmpty {
                    return null
                }
            return SignedUpdate.of(test.client.get("/shop/$build/$name").bodyAsBytes()).number
        }

        suspend fun get(path: String, vararg headers: Pair<String, String>) =
            test.client.get(path) { for ((name, value) in headers) header(name, value) }

        suspend fun head(path: String) = test.client.head(path)

        suspend fun put(path: String, body: Any, vararg headers: Pair<String, String>) =
            test.client.request(path) {
                method = HttpMethod.Put
                for ((name, value) in headers) header(name, value)
                setBody(body)
            }

        suspend fun post(path: String, body: Any, vararg headers: Pair<String, String?>) =
            test.client.post(path) {
                for ((name, value) in headers) if (value != null) header(name, value)
                setBody(body)
            }
    }

    val everybody = Plan(listOf(Step(100, hours = 1)), Stop(devices = 0))

    suspend fun pass(hours: Int) {
        time += hours.hours.inWholeMilliseconds + 1
        rollouts.tick()
    }
}
