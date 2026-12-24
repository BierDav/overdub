package at.quickme.overdub.server

import at.quickme.overdub.console.Repositories
import at.quickme.overdub.console.Repository
import com.auth0.jwk.JwkException
import com.auth0.jwk.JwkProvider
import com.auth0.jwk.JwkProviderBuilder
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTVerificationException
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.utils.io.readUTF8Line
import java.io.IOException
import java.net.URI
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Repositories on GitHub and Gitea, which agree on nearly everything that is asked here. */
class Git(
    private val auth: Auth,
    private val http: HttpClient,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** The manifest of a release, which `overdubRelease` has put into the repository. */
    class Manifest(val release: String, val target: String, val path: String)

    private class Known<T>(val value: T, val until: Long)

    private val access = ConcurrentHashMap<String, Known<Boolean>>()
    private val manifests = ConcurrentHashMap<String, Known<List<Manifest>>>()

    /** All that the user can push to, those that use Overdub first. */
    suspend fun repositories(user: User, cookie: String?): Repositories = coroutineScope {
        val problems = ArrayList<String>()
        val found =
            user.accounts.flatMap { account ->
                val host = URI(account.host).host
                val token = auth.gitToken(cookie, account)
                val list =
                    token?.let {
                        read("${api(host)}/user/repos?per_page=100&limit=50&sort=pushed", it)
                    } as? JsonArray
                if (list == null) problems += "$host did not list your repositories. Sign in again."
                list
                    .orEmpty()
                    .map { it.jsonObject }
                    .filter(::canPush)
                    .map { Triple(host, checkNotNull(token), it) }
            }
        val permits = Semaphore(PARALLEL)
        val list =
            found
                .mapIndexed { i, (host, token, item) ->
                    async {
                        val name = item.text("full_name").orEmpty()
                        val releases =
                            if (i >= LOOK_INTO) emptyList()
                            else
                                permits.withPermit {
                                    manifests("$host/$name", token, item.text("default_branch"))
                                }
                        Repository("$host/$name", name, releases.map { it.release }.distinct())
                    }
                }
                .awaitAll()
        Repositories(list.sortedBy { it.releases.isEmpty() }, problems)
    }

    /** Whoever can push to the repository decides about the app. */
    suspend fun canPush(user: User, cookie: String?, repository: String): Boolean {
        val key = "${user.id} $repository"
        access[key]
            ?.takeIf { it.until > now() }
            ?.let {
                return it.value
            }
        val (host, name) = split(repository)
        if (user.accounts.none { URI(it.host).host == host }) return false
        val token =
            token(user, cookie, repository)
                ?: throw Refused("There is no access to $host. Sign in again.", UNAVAILABLE)
        val answer =
            try {
                get("${api(host)}/repos/$name", token)
            } catch (e: IOException) {
                throw Refused("$host does not answer. Try it again.", UNAVAILABLE, e)
            }
        val status = answer.status
        // whoever must stop an update now should not read that the app does not exist
        if (!status.isSuccess() && status != HttpStatusCode.NotFound)
            throw Refused("$host does not answer (${status.value}). Try it again.", UNAVAILABLE)
        val repo = if (status.isSuccess()) Json.parseToJsonElement(answer.bodyAsText()) else null
        return (repo is JsonObject && canPush(repo)).also { access[key] = known(it) }
    }

    /** Which builds belong to which release, as pairs of a manifest and the ID of its build. */
    suspend fun releases(
        user: User,
        cookie: String?,
        repository: String,
    ): List<Pair<Manifest, String>> = coroutineScope {
        val token = token(user, cookie, repository) ?: return@coroutineScope emptyList()
        val permits = Semaphore(PARALLEL)
        manifests(repository, token, null)
            .takeLast(MAX_MANIFESTS)
            .map {
                async {
                    permits
                        .withPermit { buildOf(repository, it.path, token) }
                        ?.let { build -> it to build }
                }
            }
            .awaitAll()
            .filterNotNull()
    }

    private suspend fun token(user: User, cookie: String?, repository: String): String? =
        user.accounts
            .firstOrNull { URI(it.host).host == split(repository).first }
            ?.let { auth.gitToken(cookie, it) }

    private suspend fun manifests(
        repository: String,
        token: String,
        branch: String?,
    ): List<Manifest> {
        manifests[repository]
            ?.takeIf { it.until > now() }
            ?.let {
                return it.value
            }
        val (host, name) = split(repository)
        val tree =
            read(
                "${api(host)}/repos/$name/git/trees/${(branch ?: "HEAD").encoded()}?recursive=1&per_page=1000",
                token,
            )
                as? JsonObject
        val list =
            tree?.get("tree")?.jsonArray.orEmpty().mapNotNull { entry ->
                val path = entry.jsonObject.text("path").orEmpty()
                MANIFEST.find(path)?.let { Manifest(it.groupValues[1], it.groupValues[2], path) }
            }
        if (tree != null) manifests[repository] = known(list)
        return list
    }

    /** Only its first line: a manifest has megabytes. */
    private suspend fun buildOf(repository: String, path: String, token: String): String? {
        val (host, name) = split(repository)
        val file = path.split('/').joinToString("/") { it.encoded().replace("+", "%20") }
        val address =
            if (host == GITHUB) "${api(host)}/repos/$name/contents/$file"
            else "${api(host)}/repos/$name/raw/$file"
        return try {
            http
                .prepareGet(address) {
                    header("Authorization", "Bearer $token")
                    header("Accept", "application/vnd.github.raw+json")
                }
                .execute { answer ->
                    if (!answer.status.isSuccess()) null
                    else
                        answer
                            .bodyAsChannel()
                            .readUTF8Line(LINE)
                            ?.takeIf { it.startsWith("H\t") }
                            ?.substring(2)
                            ?.takeIf(BUILD::matches)
                }
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun read(address: String, token: String): JsonElement? =
        try {
            val answer = get(address, token)
            if (answer.status.isSuccess()) Json.parseToJsonElement(answer.bodyAsText()) else null
        } catch (_: IOException) {
            null
        }

    private suspend fun get(address: String, token: String) =
        http.get(address) {
            header("Authorization", "Bearer $token")
            header("Accept", "application/json")
        }

    private fun canPush(repository: JsonObject) =
        (repository["permissions"] as? JsonObject)?.get("push").isTrue()

    private fun JsonElement?.isTrue() = (this as? JsonPrimitive)?.booleanOrNull == true

    private fun api(host: String) =
        if (host == GITHUB) "https://api.github.com" else "https://$host/api/v1"

    private fun split(repository: String) =
        repository.substringBefore('/') to repository.substringAfter('/')

    private fun <T> known(value: T) = Known(value, now() + 5.minutes.inWholeMilliseconds)

    companion object {
        const val GITHUB = "github.com"
        private const val UNAVAILABLE = 503
        val BUILD = Regex("[0-9a-f]{16}")
        private val MANIFEST = Regex("(?:^|/)overdub/([^/]+)/([^/]+)\\.manifest$")
        private const val PARALLEL = 8
        private const val LOOK_INTO = 40
        private const val MAX_MANIFESTS = 60
        private const val LINE = 100
    }
}

/** Knows the repository that a job of GitHub Actions runs for, so its pipeline needs no secret. */
class GitHubActions(
    private val audience: String,
    private val keys: JwkProvider =
        JwkProviderBuilder(URI("$ISSUER/.well-known/jwks").toURL()).build(),
) {
    /** Null if [token] is not from GitHub, or not for this server. */
    fun repository(token: String): String? =
        try {
            val key = keys.get(JWT.decode(token).keyId).publicKey as RSAPublicKey
            JWT.require(Algorithm.RSA256(key, null))
                .withIssuer(ISSUER)
                .withAudience(audience)
                .withClaimPresence("repository")
                .build()
                .verify(token)
                .getClaim("repository")
                .asString()
                .let { "${Git.GITHUB}/$it" }
        } catch (_: JWTVerificationException) {
            null
        } catch (_: JwkException) {
            null
        }

    private companion object {
        const val ISSUER = "https://token.actions.githubusercontent.com"
    }
}
