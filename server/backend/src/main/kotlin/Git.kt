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
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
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
    private val pushable = ConcurrentHashMap<String, Known<Pushable>>()
    private val singles = ConcurrentHashMap<String, Asked>()
    private val manifests = ConcurrentHashMap<String, Known<List<Manifest>>>()

    private class Found(val repository: Repository, val changed: Instant)

    /** All that the user can push to: those that use Overdub first, then the newest changes. */
    suspend fun repositories(user: User, cookie: String?): Repositories = coroutineScope {
        val accounts = user.accounts.map { async { found(it, cookie) } }.awaitAll()
        Repositories(
            accounts
                .flatMap { it.first }
                .sortedWith(
                    compareBy<Found> { it.repository.releases.isEmpty() }
                        .thenByDescending { it.changed }
                )
                .map { it.repository },
            accounts.mapNotNull { it.second },
        )
    }

    /**
     * What an account can push to.
     *
     * @property names in lower case, because GitHub does not care
     * @property problem if it did not answer
     * @property isOpen if not, only another sign-in helps
     */
    class Pushable(
        val host: String,
        val names: Set<String>,
        val problem: String?,
        val isOpen: Boolean = true,
    )

    /**
     * For each account of the user. The same as [repositories], but without a look into them. The
     * console asks every few seconds, so a failure counts for a minute, and only for its account.
     */
    suspend fun pushable(user: User, cookie: String?): List<Pushable> = coroutineScope {
        user.accounts.map { async { pushable(user, it, cookie) } }.awaitAll()
    }

    private suspend fun pushable(user: User, account: GitAccount, cookie: String?): Pushable {
        val host = URI(account.host).host
        val key = "${user.id} $host ${account.target}"
        pushable[key]
            ?.takeIf { it.until > now() }
            ?.let {
                return it.value
            }
        // not remembered: the next sign-in may have one
        val token =
            auth.gitToken(cookie, account)
                ?: return Pushable(host, emptySet(), refusedBy(host).problem, isOpen = false)
        val list = listed(host, token)
        val names = list.items.filter(::canPush).map { "$host/${it.text("full_name")}".lowercase() }
        val found = Pushable(host, names.toSet(), list.problem.takeIf { list.isFailed })
        pushable[key] =
            if (found.problem == null) known(found)
            else Known(found, now() + 1.minutes.inWholeMilliseconds)
        return found
    }

    /** What was asked one by one for a user, and whether they can push there. */
    private class Asked(val until: Long) {
        val answers = ConcurrentHashMap<String, Boolean>()
        @Volatile var problem: String? = null
    }

    /**
     * Which of the [names] the user can push to. Others may have chosen these, and can change them
     * all the time. So it asks only for the first [MAX_ASKED] in five minutes, and also remembers
     * if there was no answer.
     *
     * @param kind has a limit of its own
     */
    suspend fun pushable(
        user: User,
        cookie: String?,
        names: List<String>,
        kind: String,
    ): Pair<Set<String>, String?> {
        val asked =
            checkNotNull(
                singles.compute("${user.id} $kind") { _, old ->
                    old?.takeIf { it.until > now() } ?: Asked(now() + 5.minutes.inWholeMilliseconds)
                }
            )
        // taken before anything is asked, because two requests can come at the same time
        val mine =
            synchronized(asked) {
                names
                    .filterNot { asked.answers.containsKey(it) }
                    .take(MAX_ASKED - asked.answers.size)
                    .onEach { asked.answers[it] = false }
            }
        // a yes counts only as long as that of canPush, which knows it for the same time
        for (name in mine + names.filter { asked.answers[it] == true }) try {
            asked.answers[name] = canPush(user, cookie, name)
        } catch (e: Refused) {
            asked.answers[name] = false
            asked.problem = e.message
        } catch (_: IOException) {
            asked.answers[name] = false
            asked.problem = "The sign-in does not answer. Try it again."
        }
        return names.filter { asked.answers[it] == true }.toSet() to asked.problem
    }

    /** @return the repositories of one account, and what went wrong */
    private suspend fun found(account: GitAccount, cookie: String?): Pair<List<Found>, String?> =
        coroutineScope {
            val host = URI(account.host).host
            val token =
                auth.gitToken(cookie, account)
                    ?: return@coroutineScope emptyList<Found>() to refusedBy(host).problem
            val list = listed(host, token)
            // for each account, or one with many repositories leaves nothing for the others
            val permits = Semaphore(PARALLEL)
            list.items
                .filter(::canPush)
                .mapIndexed { i, item ->
                    async {
                        val name = item.text("full_name").orEmpty()
                        val releases =
                            if (i >= LOOK_INTO) emptyList()
                            else
                                permits.withPermit {
                                    manifests("$host/$name", token, item.text("default_branch"))
                                }
                        Found(
                            Repository("$host/$name", name, releases.map { it.release }.distinct()),
                            changed(item),
                        )
                    }
                }
                .awaitAll() to list.problem
        }

    /**
     * @property problem what is missing
     * @property isFailed whether it may be there the next time
     */
    private class Listed(
        val items: List<JsonObject>,
        val problem: String? = null,
        val isFailed: Boolean = false,
    )

    /** All pages, the newest changes first. */
    private suspend fun listed(host: String, token: String): Listed = coroutineScope {
        val nothing = refusedBy(host)
        val address =
            if (host == GITHUB) "${api(host)}/user/repos?sort=pushed&per_page=100"
            else {
                // Gitea has the same address, but cannot sort there
                val user = read("${api(host)}/user", token) as? JsonObject
                val id = user?.text("id") ?: return@coroutineScope nothing
                "${api(host)}/repos/search?uid=$id&sort=updated&order=desc&limit=50"
            }
        val first = page("$address&page=1", token) ?: return@coroutineScope nothing
        val others =
            (2..minOf(first.last, MAX_PAGES))
                .map { async { page("$address&page=$it", token) } }
                .awaitAll()
        val items = first.items + others.flatMap { it?.items.orEmpty() }
        // something may have been pushed in between, and then a page repeats one
        val all = items.distinctBy { it.text("full_name") }
        when {
            null in others ->
                Listed(all, "$host did not list all of your repositories. Try it again.", true)
            first.last > MAX_PAGES ->
                Listed(
                    all,
                    "You have more than ${items.size} repositories on $host. Only those with the newest changes are here.",
                )
            else -> Listed(all)
        }
    }

    private fun refusedBy(host: String) =
        Listed(emptyList(), "$host did not list your repositories. Sign in again.", true)

    private class ListPage(val items: List<JsonObject>, val last: Int)

    private suspend fun page(address: String, token: String): ListPage? =
        try {
            val answer = get(address, token)
            if (!answer.status.isSuccess()) null
            else {
                val body = Json.parseToJsonElement(answer.bodyAsText())
                // a search of Gitea has the list in an object
                val items = (body as? JsonObject)?.get("data") ?: body
                val last = LAST_PAGE.find(answer.headers["Link"].orEmpty())?.groupValues?.get(1)
                ListPage(items.jsonArray.map { it.jsonObject }, last?.toIntOrNull() ?: 1)
            }
        } catch (_: IOException) {
            null
        }

    private fun changed(repository: JsonObject): Instant =
        try {
            // GitHub changes updated_at also for a star
            val time = repository.text("pushed_at") ?: repository.text("updated_at").orEmpty()
            OffsetDateTime.parse(time).toInstant()
        } catch (_: DateTimeParseException) {
            Instant.EPOCH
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
        /** Without anything that makes one repository look like many. */
        val NAME = Regex("[A-Za-z0-9.:-]+/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
        private const val UNAVAILABLE = 503
        private const val MAX_ASKED = 20
        val BUILD = Regex("[0-9a-f]{16}")
        private val MANIFEST = Regex("(?:^|/)overdub/([^/]+)/([^/]+)\\.manifest$")
        private const val PARALLEL = 8
        /** For each account. Every one of them costs a request, and GitHub allows 5,000 an hour. */
        private const val LOOK_INTO = 40
        /** 1,000 repositories on GitHub, and 500 on Gitea. */
        private const val MAX_PAGES = 10
        private val LAST_PAGE = Regex("[?&]page=(\\d+)[^>]*>;\\s*rel=\"last\"")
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
