package at.quickme.overdub.server

import at.quickme.overdub.console.App
import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Release
import at.quickme.overdub.console.RemovedKeys
import at.quickme.overdub.console.Token
import at.quickme.overdub.console.Track
import at.quickme.overdub.server.KeyCopies.Companion.leaveKeys
import java.sql.ResultSet
import java.text.Normalizer
import java.util.Base64
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlinx.serialization.json.Json

/** The apps of this server, and who may do something with them: whoever can push to their code. */
class Apps(
    private val db: Database,
    val git: Git,
    private val rollouts: Rollouts,
    private val messages: Messages,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val keys = KeyCopies(db, now)

    private class Row(val app: App, val createdBy: String)

    private suspend fun row(id: String): Row? = db.use {
        one("SELECT * FROM apps WHERE id = ?", id, row = ::row)
    }

    private fun row(result: ResultSet) =
        Row(
            App(
                id = result.getString("id"),
                name = result.getString("name"),
                repository = result.getString("repository"),
                publicKey = result.getString("public_key"),
                plan = Json.decodeFromString(result.getString("plan")),
            ),
            result.getString("created_by"),
        )

    /** The first one of each repository comes before the second one of any. */
    private suspend fun rows(share: Share): List<Row> = db.use {
        query(
            """SELECT * FROM (SELECT a.*, row_number() OVER (PARTITION BY ${share.by("created_by")} ORDER BY created_at, id) AS place
            FROM apps a WHERE ${share.which("created_by")}) r WHERE place <= 1000 ORDER BY place, created_at, id LIMIT 10000""",
            *share.values,
            row = ::row,
        )
    }

    /**
     * What the user may see. The database looks only for that: whoever may sign in can connect as
     * many apps as they like, and neither these nor a limit may hide those of others.
     */
    private suspend fun shares(user: User, cookie: String?): Pair<List<Share>, String?> {
        if (user.isAdmin) return listOf(Share.Everything) to null
        val (names, problem) = pushable(user, cookie)
        return listOf(Share.Own(user.id)) + names.chunked(AT_ONCE).map(Share::Of) to problem
    }

    /**
     * It asks what the user can push to, and not for each repository whether they can: others have
     * chosen those, and can have connected thousands.
     */
    private suspend fun pushable(user: User, cookie: String?): Pair<List<String>, String?> {
        // the oldest first
        val connected = db.use {
            query(
                """SELECT lower(repository) AS name, max(CASE WHEN owner = ? THEN 1 ELSE 0 END) AS is_own
                FROM (SELECT repository, created_by AS owner, created_at AS since FROM apps
                UNION ALL SELECT repository, owner, app_since FROM key_copies WHERE app IS NULL) a
                WHERE repository IS NOT NULL GROUP BY 1 ORDER BY 2 DESC, min(since) LIMIT 1000""",
                user.id,
            ) {
                it.getString(1) to (it.getInt(2) == 1)
            }
        }
        if (connected.isEmpty()) return emptyList<String>() to null
        val accounts = git.pushable(user, cookie)
        val names = accounts.flatMap { it.names }.toMutableSet()
        var problem = accounts.firstNotNullOfOrNull { it.problem }
        // a list has the present name of each, and at most the 1,000 with the newest changes
        val hosts = accounts.filter { it.isOpen }.map { it.host }
        val missing = connected.filter { (name, _) ->
            name !in names && name.substringBefore('/') in hosts
        }
        val (own, others) = missing.partition { it.second }
        for ((kind, some) in listOf("own" to own, "others" to others)) {
            val (found, failure) = git.pushable(user, cookie, some.map { it.first }, kind)
            names += found
            problem = problem ?: failure
        }
        return names.toList() to problem
    }

    private suspend fun may(user: User, cookie: String?, row: Row): Boolean =
        may(user, cookie, row.app.repository, row.createdBy)

    private suspend fun may(user: User, cookie: String?, repository: String?, owner: String) =
        user.isAdmin ||
            // whoever leaves the repository also leaves the app, even if they have connected it
            repository?.let { git.canPush(user, cookie, it) } ?: (owner == user.id)

    /** Those that the user has not heard of do not exist for them. */
    suspend fun check(user: User, cookie: String?, id: String): App =
        row(id)?.takeIf { may(user, cookie, it) }?.app
            ?: throw Refused(
                "There is no app $id, or you cannot push to its repository.",
                NOT_FOUND,
            )

    suspend fun all(user: User, cookie: String?): List<App> =
        visible(user, cookie).map { row ->
            row.app.copy(
                devices = devices(row.app.id),
                rollouts = rollouts.all(row.app.id).take(1),
            )
        }

    /** If GitHub does not answer, the apps on Gitea are still there. */
    private suspend fun visible(user: User, cookie: String?): List<Row> {
        val (shares, problem) = shares(user, cookie)
        val found = shares.flatMap { rows(it) }
        if (found.isEmpty()) problem?.let { throw Refused(it, status = 503) }
        return found.sortedBy { it.app.name }
    }

    suspend fun one(user: User, cookie: String?, id: String): App {
        val app = check(user, cookie, id)
        return app.copy(
            devices = devices(id),
            rollouts = rollouts.all(id),
            hook = db.use { hook(id) },
            tracks = tracks(id),
            releases = releases(id),
            keys = keys.all(id),
            tokens =
                db.use {
                    query(
                        "SELECT id, name, created_at, used_at, tracks_only FROM tokens WHERE app = ? ORDER BY created_at DESC LIMIT $MAX_SHOWN",
                        id,
                    ) {
                        Token(
                            it.getString(1),
                            it.getString(2),
                            it.getLong(3),
                            it.longOrNull("used_at"),
                            it.getInt("tracks_only") == 1,
                        )
                    }
                },
        )
    }

    private suspend fun tracks(app: String): List<Track> = db.use {
        query(
            "SELECT * FROM tracks WHERE app = ? AND ended_at IS NULL ORDER BY updated_at DESC LIMIT 100",
            app,
        ) {
            Track(
                branch = it.getString("branch"),
                name = it.getString("name"),
                title = it.getString("title"),
                pull = it.longOrNull("pull")?.toInt(),
                commit = it.getString("commit_id"),
                changes = it.getInt("changes") == 1,
                machine = it.getString("machine"),
                updatedAt = it.getLong("updated_at"),
            )
        }
    }

    /** Seen in the last 30 days. */
    private suspend fun devices(app: String): Int = db.use {
        count("SELECT count(*) FROM devices WHERE app = ? AND seen_at > ?", app, month())
    }

    /** Those of the repository, and the most used ones of the others. */
    private suspend fun releases(app: String): List<Release> = db.use {
        val known =
            query(
                """SELECT r.build, r.name, r.target, (SELECT count(*) FROM devices d
                WHERE d.app = r.app AND d.build = r.build AND d.seen_at > ?)
                FROM releases r WHERE r.app = ? LIMIT 10000""",
                month(),
                app,
            ) {
                Release(it.getString(1), it.getString(2), it.getString(3), it.getInt(4))
            }
        val others =
            query(
                """SELECT build, count(*) FROM devices WHERE app = ? AND seen_at > ?
                AND build NOT IN (SELECT build FROM releases WHERE app = ?)
                GROUP BY build ORDER BY 2 DESC LIMIT $MAX_SHOWN""",
                app,
                month(),
                app,
            ) {
                Release(it.getString(1), devices = it.getInt(2))
            }
        (known + others).sortedByDescending { it.devices }
    }

    private fun month() = now() - 30.days.inWholeMilliseconds

    suspend fun connect(user: User, cookie: String?, settings: AppSettings): App {
        check(settings)
        val repository = settings.repository
        if (repository != null && !Git.NAME.matches(repository))
            throw Refused("$repository is not the name of a repository.")
        if (repository != null && !user.isAdmin && !git.canPush(user, cookie, repository))
            throw Refused("You cannot push to $repository.", FORBIDDEN)
        val hook = hook(settings, "")
        // é is e and an accent
        val name =
            Normalizer.normalize(settings.name.lowercase(), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}"), "")
        val wish = name.replace(Regex("[^a-z0-9]+"), "-").trim('-').take(MAX_ID).ifEmpty { "app" }
        val id = db.use {
            val id =
                (sequenceOf(wish) + generateSequence(2) { it + 1 }.map { "$wish-$it" }).first {
                    it !in RESERVED && count("SELECT count(*) FROM apps WHERE id = ?", it) == 0
                }
            run(
                "INSERT INTO apps (id, name, public_key, plan, repository, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id,
                settings.name.trim(),
                settings.publicKey.trim(),
                Json.encodeToString(settings.plan),
                repository,
                user.id,
                now(),
            )
            hook?.let { setHook(id, it) }
            id
        }
        sync(user, cookie, id)
        return one(user, cookie, id)
    }

    suspend fun change(user: User, cookie: String?, id: String, settings: AppSettings): App {
        check(user, cookie, id)
        check(settings)
        val hook = hook(settings, db.use { hook(id) })
        // later than every key before it, also if the clock was set back
        val time = now()
        db.use {
            run(
                """UPDATE apps SET name = ?, public_key = ?, plan = ?,
                key_since = CASE WHEN public_key = ? THEN key_since
                WHEN key_since < ? THEN ? ELSE key_since + 1 END WHERE id = ?""",
                settings.name.trim(),
                settings.publicKey.trim(),
                Json.encodeToString(settings.plan),
                settings.publicKey.trim(),
                time,
                time,
                id,
            )
            hook?.let { setHook(id, it) }
        }
        return one(user, cookie, id)
    }

    /**
     * Checked only if it is another one: its name may not be there for a moment.
     *
     * @return null if it stays, whatever it is by then
     */
    private suspend fun hook(settings: AppSettings, before: String): String? {
        val new = settings.hook?.trim() ?: return null
        if (new.isNotEmpty() && new != before) messages.check(new)
        return new
    }

    /** Sends a test message. */
    suspend fun message(user: User, cookie: String?, id: String) {
        check(user, cookie, id)
        messages.test(id)
    }

    private fun check(settings: AppSettings) {
        if (settings.name.isBlank() || settings.name.length > MAX_NAME)
            throw Refused("Give the app a name.")
        settings.plan.problem()?.let { throw Refused(it) }
        val key = settings.publicKey.trim()
        if (key.isEmpty()) return
        val point = runCatching { Base64.getDecoder().decode(key) }.getOrNull()
        if (point?.size != KEY_SIZE || point[0].toInt() != UNCOMPRESSED)
            throw Refused("That is not a public key. `overdub keygen` prints it, 88 characters.")
    }

    suspend fun remove(user: User, cookie: String?, id: String) {
        check(user, cookie, id)
        db.use {
            leaveKeys(id, user.name, now())
            run("DELETE FROM apps WHERE id = ?", id)
        }
    }

    /** Of apps that are gone, for those who could still manage them. */
    suspend fun removedKeys(user: User, cookie: String?): List<RemovedKeys> {
        val (shares, problem) = shares(user, cookie)
        val found = shares.flatMap { keys.removed(it) }
        if (found.isEmpty()) problem?.let { throw Refused(it, status = 503) }
        return found.sortedByDescending { it.at }.map { keys.shown(it) }
    }

    suspend fun removedKeys(user: User, cookie: String?, id: String): String =
        keys
            .removedWith(id)
            ?.takeIf { may(user, cookie, it.repository, it.owner) }
            ?.let { keys.file(it) }
            .orEmpty()

    /** Reads from the repository which build is which release. */
    suspend fun sync(user: User, cookie: String?, id: String) {
        val repository = row(id)?.app?.repository ?: return
        val found = git.releases(user, cookie, repository)
        db.use {
            for ((manifest, build) in found) run(
                """INSERT INTO releases (app, build, name, target) VALUES (?, ?, ?, ?)
                ON CONFLICT (app, build) DO UPDATE SET name = excluded.name, target = excluded.target""",
                id,
                build,
                manifest.release,
                manifest.target,
            )
        }
    }

    // ---- tokens that can only publish

    /** Those for tracks come from [Signing.token]. */
    suspend fun token(user: User, cookie: String?, id: String, name: String): String {
        check(user, cookie, id)
        return db.use { addToken(id, name, now()) }
    }

    suspend fun revoke(user: User, cookie: String?, id: String, token: String) {
        check(user, cookie, id)
        db.use { run("DELETE FROM tokens WHERE app = ? AND id = ?", id, token) }
    }

    /** Also those for tracks. Whoever has stolen a token may have made many more with it. */
    suspend fun revokeAll(user: User, cookie: String?, id: String) {
        check(user, cookie, id)
        db.use {
            // PostgreSQL would not show one that somebody is making at the same time
            run("UPDATE apps SET id = id WHERE id = ?", id)
            run("DELETE FROM tokens WHERE app = ?", id)
        }
    }

    /** What somebody wants to do with a token. */
    enum class Right {
        /** To Main, with updates that are signed with its key. */
        PUBLISH,
        /**
         * The server signs it, so a job of a pull request is not enough: anybody could write it.
         */
        PUBLISH_TRACK,
        /** Give a track the number of its pull request, or end it. */
        NAME_TRACK,
        /** Bring the key for tracks, or make tokens that open it. */
        SET_UP_TRACKS,
        /** Add encrypted copies of the signing keys, and get them. */
        KEEP_KEYS,
    }

    /** @return who publishes, for the log */
    suspend fun publisher(
        id: String,
        token: String,
        actions: GitHubActions,
        right: Right = Right.PUBLISH,
    ): String {
        if (token.startsWith(PREFIX)) {
            val hash = Auth.hash(token)
            val (name, tracksOnly) =
                db.use {
                    run(
                        "UPDATE tokens SET used_at = ? WHERE hash = ? AND app = ?",
                        now(),
                        hash,
                        id,
                    )
                    one(
                        "SELECT name, tracks_only FROM tokens WHERE hash = ? AND app = ?",
                        hash,
                        id,
                    ) {
                        it.getString(1) to (it.getInt(2) == 1)
                    }
                } ?: throw Refused("The token is not one of $id.", UNAUTHORIZED)
            if (tracksOnly && right != Right.PUBLISH_TRACK && right != Right.NAME_TRACK)
                throw Refused("This token can only publish tracks.", FORBIDDEN)
            return name
        }
        val repository =
            actions.repository(token) ?: throw Refused("The token is not right.", UNAUTHORIZED)
        if (!repository.equals(row(id)?.app?.repository, ignoreCase = true))
            throw Refused("$repository is not the repository of $id.", FORBIDDEN)
        if (right != Right.PUBLISH && right != Right.NAME_TRACK)
            throw Refused("This needs a token of the app, not a job of GitHub Actions.", FORBIDDEN)
        return "GitHub Actions"
    }

    internal companion object {
        const val PREFIX = "overdub_"
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val MAX_NAME = 80
        /** Anybody can make up devices, and somebody with a token more tokens. */
        const val MAX_SHOWN = 200
        /** How many names are in one query. */
        const val AT_ONCE = 500
        const val MAX_ID = 40
        const val KEY_SIZE = 65
        const val UNCOMPRESSED = 4
        val RESERVED = setOf("api", "health", "assets")
    }
}

/**
 * @param signingKey what the token opens, encrypted with it. See [Signing].
 * @return the new token, which nobody can read again
 */
internal fun Transaction.addToken(
    app: String,
    name: String,
    now: Long,
    tracksOnly: Boolean = false,
    signingKey: (String) -> String? = { null },
): String {
    val token = Apps.PREFIX + Secrets.random()
    run(
        "INSERT INTO tokens (hash, id, app, name, created_at, tracks_only, signing_key) VALUES (?, ?, ?, ?, ?, ?, ?)",
        Auth.hash(token),
        UUID.randomUUID().toString(),
        app,
        name.trim().take(Apps.MAX_NAME).ifEmpty { "Token" },
        now,
        if (tracksOnly) 1 else 0,
        signingKey(token),
    )
    return token
}

/**
 * Apps that somebody may see, as a condition for the database.
 *
 * @property values for the condition
 */
internal sealed class Share(vararg val values: String) {
    /** @param owner the column with who has connected it */
    abstract fun which(owner: String): String

    /** Who or what can have very many. */
    open fun by(owner: String) = "lower(repository)"

    /** For the admin. */
    object Everything : Share() {
        override fun which(owner: String) = "1 = 1"

        override fun by(owner: String) = owner
    }

    /** Without a repository, an app belongs to whoever has connected it. */
    class Own(user: String) : Share(user) {
        override fun which(owner: String) = "repository IS NULL AND $owner = ?"
    }

    /** @param repositories in lower case */
    class Of(repositories: List<String>) : Share(*repositories.toTypedArray()) {
        override fun which(owner: String) = "lower(repository) IN (${values.joinToString { "?" }})"
    }
}
