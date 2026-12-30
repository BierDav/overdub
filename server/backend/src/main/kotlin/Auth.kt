package at.quickme.overdub.server

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * A Git account that is linked to the user at the sign-in provider.
 *
 * @property target what the provider calls it
 */
@Serializable data class GitAccount(val host: String, val target: String, val login: String?)

/** Somebody who is signed in. Encrypted in the database, because it has tokens in it. */
@Serializable
data class User(
    val id: String,
    val name: String,
    val isAdmin: Boolean = false,
    val accounts: List<GitAccount> = emptyList(),
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresAt: Long = 0,
)

/**
 * Sign-in with OpenID Connect. The provider also knows the Git accounts of the user and hands out
 * their tokens, so nobody has to link a repository or create a token here. Logto calls this
 * "identities" and "account API". Schmäh does the same.
 */
class Auth(
    private val settings: Settings,
    private val db: Database,
    private val http: HttpClient,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable private class Attempt(val state: String, val verifier: String, val until: Long)

    @Serializable
    private class Tokens(
        @SerialName("access_token") val accessToken: String? = null,
        @SerialName("refresh_token") val refreshToken: String? = null,
        @SerialName("expires_in") val expiresIn: Long = 3600,
        val error: String? = null,
    )

    @Serializable
    private class Endpoints(
        @SerialName("authorization_endpoint") val authorization: String,
        @SerialName("token_endpoint") val token: String,
        @SerialName("userinfo_endpoint") val userInfo: String,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val secrets = Secrets(settings.sessionSecret)
    private var endpoints: Endpoints? = null
    /** A provider may end a login if somebody uses an old refresh token, so only one at a time. */
    private val refreshing = Mutex()

    private suspend fun endpoints(provider: Settings.Provider): Endpoints =
        endpoints
            ?: json
                .decodeFromString<Endpoints>(
                    http.get("${provider.issuer}/.well-known/openid-configuration").bodyAsText()
                )
                .also { endpoints = it }

    private fun provider() =
        settings.provider ?: throw Refused("This server has no sign-in provider.", NOT_FOUND)

    /** @return where the browser has to go, and a cookie that it has to bring back */
    suspend fun begin(): Pair<String, String> {
        val provider = provider()
        val attempt =
            Attempt(Secrets.random(), Secrets.random(), now() + ATTEMPT.inWholeMilliseconds)
        val query =
            mapOf(
                "client_id" to provider.client,
                "redirect_uri" to provider.redirect,
                "response_type" to "code",
                "scope" to provider.scopes,
                "state" to attempt.state,
                "code_challenge" to Secrets.encode(Secrets.sha256(attempt.verifier)),
                "code_challenge_method" to "S256",
            ) +
                // without it, providers ignore offline_access and the login ends after an hour
                if ("offline_access" in provider.scopes) mapOf("prompt" to "consent")
                else emptyMap()
        val address =
            endpoints(provider).authorization +
                query.entries.joinToString("&", "?") { (key, value) -> "$key=${value.encoded()}" }
        return address to secrets.seal(Json.encodeToString(attempt))
    }

    /** @return the cookie of the new session */
    suspend fun finish(code: String, state: String, cookie: String): String {
        val provider = provider()
        val attempt = secrets.open(cookie)?.let { Json.decodeFromString<Attempt>(it) }
        if (attempt == null || attempt.until < now() || !Secrets.same(attempt.state, state))
            throw Refused("The sign-in took too long. Try it again.", UNAUTHORIZED)
        val tokens =
            tokens(
                provider,
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to provider.redirect,
                    "code_verifier" to attempt.verifier,
                ),
            )
        val token =
            tokens.accessToken
                ?: throw Refused("${provider.name} refused the sign-in.", UNAUTHORIZED)
        val answer =
            http.get(endpoints(provider).userInfo) {
                header("Authorization", "Bearer $token")
            }
        if (!answer.status.isSuccess())
            throw Refused("${provider.name} did not say who you are.", UNAUTHORIZED)
        val info = json.parseToJsonElement(answer.bodyAsText()).jsonObject
        val id =
            info.text("sub")
                ?: throw Refused("${provider.name} did not say who you are.", UNAUTHORIZED)
        return open(
            User(
                id = id,
                name = info.text("name") ?: info.text("username") ?: info.text("email") ?: id,
                accounts = accounts(info["identities"] as? JsonObject),
                accessToken = token,
                refreshToken = tokens.refreshToken,
                expiresAt = now() + tokens.expiresIn * 1000,
            )
        )
    }

    private fun accounts(identities: JsonObject?): List<GitAccount> =
        identities.orEmpty().mapNotNull { (target, identity) ->
            val host =
                when {
                    "github" in target.lowercase() -> "https://github.com"
                    "gitea" in target.lowercase() -> settings.gitea ?: return@mapNotNull null
                    else -> return@mapNotNull null
                }
            val details = (identity as? JsonObject)?.get("details") as? JsonObject
            val raw = details?.get("rawData") as? JsonObject
            val login =
                (raw?.get("userInfo") as? JsonObject)?.text("login")
                    ?: raw?.text("login")
                    ?: details?.text("preferred_username")
                    ?: details?.text("name")
            GitAccount(host, target, login)
        }

    private suspend fun tokens(provider: Settings.Provider, form: Map<String, String>): Tokens {
        val answer: HttpResponse =
            http.submitForm(
                endpoints(provider).token,
                parameters {
                    append("client_id", provider.client)
                    provider.secret?.let { append("client_secret", it) }
                    form.forEach { (key, value) -> append(key, value) }
                },
            )
        return json.decodeFromString(answer.bodyAsText())
    }

    /** @return the cookie of a session with all rights */
    suspend fun admin(token: String): String {
        val expected = settings.adminToken
        if (expected == null || !Secrets.same(token, expected))
            throw Refused("That token is not right.", UNAUTHORIZED)
        return open(User(id = "admin", name = "Administrator", isAdmin = true))
    }

    /** Another session of the same user, for the console as an app of its own. */
    suspend fun another(user: User): String = open(user)

    private suspend fun open(user: User): String {
        val id = Secrets.random()
        db.use {
            run("DELETE FROM sessions WHERE expires_at < ?", now())
            run(
                "INSERT INTO sessions (id, secret, expires_at) VALUES (?, ?, ?)",
                hash(id),
                secrets.seal(Json.encodeToString(user)),
                now() + SESSION.inWholeMilliseconds,
            )
        }
        return id
    }

    suspend fun user(cookie: String?): User? {
        if (cookie == null) return null
        return db.use {
                query(
                    "SELECT secret FROM sessions WHERE id = ? AND expires_at > ?",
                    hash(cookie),
                    now(),
                ) {
                    it.getString(1)
                }
            }
            .firstOrNull()
            ?.let(secrets::open)
            ?.let { json.decodeFromString<User>(it) }
    }

    suspend fun close(cookie: String?) {
        if (cookie != null) db.use { run("DELETE FROM sessions WHERE id = ?", hash(cookie)) }
    }

    /** The token of a linked Git account, for as long as the login at the provider lasts. */
    suspend fun gitToken(cookie: String?, account: GitAccount): String? {
        val provider = settings.provider ?: return null
        val token = accessToken(cookie ?: return null, provider) ?: return null
        val origin = provider.issuer.split('/').take(ORIGIN).joinToString("/")
        val answer =
            http.get("$origin/api/my-account/identities/${account.target.encoded()}/access-token") {
                header("Authorization", "Bearer $token")
            }
        if (!answer.status.isSuccess()) return null
        val body = json.parseToJsonElement(answer.bodyAsText()).jsonObject
        return body.text("accessToken") ?: body.text("access_token")
    }

    private suspend fun accessToken(cookie: String, provider: Settings.Provider): String? =
        refreshing.withLock {
            val user = user(cookie) ?: return null
            if (user.expiresAt > now() + 1.minutes.inWholeMilliseconds) return user.accessToken
            val refresh = user.refreshToken ?: return null
            val tokens =
                tokens(provider, mapOf("grant_type" to "refresh_token", "refresh_token" to refresh))
            val new =
                user.copy(
                    accessToken = tokens.accessToken,
                    refreshToken = tokens.refreshToken ?: refresh,
                    expiresAt = now() + tokens.expiresIn * 1000,
                )
            if (tokens.accessToken != null)
                db.use {
                    run(
                        "UPDATE sessions SET secret = ? WHERE id = ?",
                        secrets.seal(Json.encodeToString(new)),
                        hash(cookie),
                    )
                }
            tokens.accessToken
        }

    companion object {
        private const val NOT_FOUND = 404
        private const val UNAUTHORIZED = 401
        private const val ORIGIN = 3
        private val ATTEMPT = 10.minutes
        val SESSION = 7.days

        /** Whoever reads the database must not be able to use what is in it. */
        fun hash(text: String) = Secrets.sha256(text).toHexString()
    }
}

fun Map<String, JsonElement>.text(key: String): String? =
    (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
