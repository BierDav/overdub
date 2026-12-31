package at.quickme.overdub.console

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

/** What a browser and an app of its own do differently. */
interface Platform {
    val http: HttpClient

    /** Of the server, without a slash at the end. */
    val address: String

    /** Only for the app of its own: a browser has a cookie. */
    val session: String?
        get() = null

    /** Such as `/apps/shop`. It is a state of Compose. */
    var path: String

    fun open(address: String)

    /** Puts it into the clipboard. */
    fun copy(text: String)

    /** The [session] is over. A browser only has to show the sign-in. */
    fun signedOut() {}
}

/** @property status 0 if the server did not answer */
class Failed(message: String, val status: Int, cause: Throwable? = null) : Exception(message, cause)

class Client(val platform: Platform) {
    /** Changes whenever something was sent, so that all screens read again. */
    var changes by mutableStateOf(0)
        private set

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun session(): Session = json.decodeFromString(send(HttpMethod.Get, "/session"))

    suspend fun signIn(token: String) = change {
        send(HttpMethod.Post, "/auth/token", Json.encodeToString(Name(token)))
    }

    suspend fun signOut() = change { send(HttpMethod.Post, "/auth/logout") }

    /** For the console as an app of its own. */
    suspend fun code(): String =
        json.decodeFromString<Name>(send(HttpMethod.Post, "/auth/code")).name

    suspend fun repositories(): Repositories =
        json.decodeFromString(send(HttpMethod.Get, "/repositories"))

    suspend fun apps(): List<App> = json.decodeFromString(send(HttpMethod.Get, "/apps"))

    suspend fun app(id: String): App = json.decodeFromString(send(HttpMethod.Get, "/apps/$id"))

    suspend fun connect(settings: AppSettings): App = change {
        json.decodeFromString(send(HttpMethod.Post, "/apps", Json.encodeToString(settings)))
    }

    suspend fun change(app: String, settings: AppSettings) = change {
        send(HttpMethod.Put, "/apps/$app", Json.encodeToString(settings))
    }

    suspend fun sync(app: String) = change { send(HttpMethod.Post, "/apps/$app/sync") }

    suspend fun remove(app: String) = change { send(HttpMethod.Delete, "/apps/$app") }

    suspend fun token(app: String, name: String): String = change {
        val wish = Json.encodeToString(NewToken(name))
        json.decodeFromString<Name>(send(HttpMethod.Post, "/apps/$app/tokens", wish)).name
    }

    suspend fun endTrack(app: String, track: String) = change {
        send(HttpMethod.Delete, "/apps/$app/tracks/$track")
    }

    /** Sends a test message to the address in the settings. */
    suspend fun message(app: String) = change { send(HttpMethod.Post, "/apps/$app/message") }

    suspend fun revoke(app: String, token: String) = change {
        send(HttpMethod.Delete, "/apps/$app/tokens/$token")
    }

    suspend fun revokeAll(app: String) = change { send(HttpMethod.Delete, "/apps/$app/tokens") }

    /** @param file what is in `overdub.keys` */
    suspend fun addKeys(app: String, file: String) = change {
        send(HttpMethod.Post, "/apps/$app/keys", Json.encodeToString(Name(file)))
    }

    /** The file with all copies. */
    suspend fun keys(path: String): String = send(HttpMethod.Get, path)

    suspend fun removedKeys(): List<RemovedKeys> =
        json.decodeFromString(send(HttpMethod.Get, "/removed-keys"))

    suspend fun rollout(id: String): Rollout =
        json.decodeFromString(send(HttpMethod.Get, "/rollouts/$id"))

    /** @param rollout as the user has seen it: the server does not go on if it has changed. */
    suspend fun act(rollout: Rollout, action: String) = change {
        val seen = Json.encodeToString(Seen(rollout.step, rollout.plan, rollout.stepSince))
        send(HttpMethod.Post, "/rollouts/${rollout.id}/$action", seen)
    }

    suspend fun plan(rollout: String, plan: Plan) = change {
        send(HttpMethod.Put, "/rollouts/$rollout/plan", Json.encodeToString(plan))
    }

    private suspend fun <T> change(action: suspend () -> T): T = action().also { changes++ }

    private suspend fun send(method: HttpMethod, path: String, body: String? = null): String {
        val answer =
            try {
                platform.http.request(platform.address + "/api" + path) {
                    this.method = method
                    platform.session?.let { header("X-Overdub-Session", it) }
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // every platform has exceptions of its own for this, and in a browser no Exception
                throw Failed("The server does not answer.", 0, e)
            }
        val text = answer.bodyAsText()
        if (answer.status.isSuccess()) return text
        val problem = runCatching { json.decodeFromString<Problem>(text).message }.getOrNull()
        throw Failed(
            problem ?: "The server had a problem (${answer.status.value}).",
            answer.status.value,
        )
    }
}
