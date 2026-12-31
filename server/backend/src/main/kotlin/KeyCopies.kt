package at.quickme.overdub.server

import at.quickme.overdub.console.KeyCopy
import at.quickme.overdub.console.RemovedKeys
import io.ktor.http.ContentDisposition
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.time.Duration.Companion.days

/**
 * The signing keys of the apps, as `overdub key save` has encrypted them. The server cannot open
 * them, and does not know whether anybody can, see ADR 0026.
 *
 * Nothing here is ever replaced or deleted while the app is connected: somebody may have stolen a
 * token, and the copy is for that day. When it is disconnected, its copies stay for [KEPT].
 */
class KeyCopies internal constructor(private val db: Database, private val now: () -> Long) {
    /**
     * @param byToken a stolen one can fill only its own places, so whoever signs in always has room
     * @throws Refused if it is no such file, or there are too many
     */
    suspend fun add(app: String, text: String, who: String, byToken: Boolean) {
        val content = checked(text)
        db.use {
            // so that a second one waits here until this one is done, also with PostgreSQL
            run("UPDATE apps SET id = id WHERE id = ?", app)
            val isThere =
                count("SELECT count(*) FROM key_copies WHERE app = ? AND content = ?", app, content)
            if (isThere > 0) return@use
            val others =
                count(
                    "SELECT count(*) FROM key_copies WHERE app = ? AND by_token = ?",
                    app,
                    if (byToken) 1 else 0,
                )
            if (others >= MAX_COPIES)
                throw Refused(
                    "There are $MAX_COPIES copies already, and none is ever deleted." +
                        if (byToken) " Sign in to the console and add this one there." else ""
                )
            val added =
                run(
                    """INSERT INTO key_copies (id, app, app_id, app_name, app_since, repository, owner,
                    content, who, by_token, created_at)
                    SELECT ?, id, id, name, created_at, repository, created_by, ?, ?, ?, ? FROM apps WHERE id = ?""",
                    UUID.randomUUID().toString(),
                    content,
                    who.printable(),
                    if (byToken) 1 else 0,
                    now(),
                    app,
                )
            if (added == 0) throw Refused("There is no app $app.", Apps.NOT_FOUND)
        }
    }

    /** What the console shows. */
    suspend fun all(app: String): List<KeyCopy> = db.use { rows("app = ?", app) }.map(::shown)

    /** All of them in one file, which `overdub key restore` reads. The newest one is first. */
    suspend fun file(app: String): String = db.use { rows("app = ?", app) }.let(::file)

    /** The key that the app has now, and in each further line those that a copy claims to have. */
    suspend fun claims(app: String): String {
        val (key, copies) =
            db.use {
                one("SELECT public_key FROM apps WHERE id = ?", app) { it.getString(1) } to
                    rows("app = ?", app)
            }
        return (listOf("app ${key.orEmpty()}") +
                copies.map { "copy ${publicKeys(it.content).joinToString(" ")}" })
            .joinToString("\n")
    }

    // ---- of apps that were disconnected

    /**
     * An app that is gone, with its copies.
     *
     * @property id not only its name, which a new app can have by now
     * @property owner who has connected it
     */
    internal class Removed(
        val id: String,
        val name: String,
        val repository: String?,
        val owner: String,
        val at: Long,
        val by: String,
    )

    /** Who may restore: whoever can push to the [repository], or the [owner] if there is none. */
    internal data class Place(val repository: String?, val owner: String)

    /**
     * All of them, and not only the first: whoever may sign in can connect and disconnect as many
     * apps as they like, and must not hide those of others with them.
     */
    internal suspend fun places(): List<Place> {
        val places = mutableListOf<Place>()
        do {
            val last = places.lastOrNull()
            val more = db.use {
                query(
                    """SELECT DISTINCT coalesce(repository, '') AS repository, $OWNER AS owner FROM key_copies
                    WHERE app IS NULL AND (coalesce(repository, ''), $OWNER) > (?, ?) ORDER BY 1, 2 LIMIT $PAGE""",
                    last?.repository.orEmpty(),
                    last?.owner.orEmpty(),
                ) {
                    Place(it.getString(1).ifEmpty { null }, it.getString(2))
                }
            }
            places += more
        } while (more.size == PAGE)
        return places
    }

    /**
     * The oldest apps first. So whoever can push there, too, does not hide one behind others that
     * they connect afterwards.
     */
    internal suspend fun removed(place: Place): List<Removed> = db.use {
        query(
            """SELECT min(id) AS id, max(app_name) AS app_name, max(repository) AS repository,
            max(owner) AS owner, max(removed_at) AS removed_at, max(removed_by) AS removed_by
            FROM key_copies WHERE app IS NULL AND coalesce(repository, '') = ? AND $OWNER = ?
            GROUP BY app_id, app_since ORDER BY app_since, 1 LIMIT $PAGE""",
            place.repository.orEmpty(),
            place.owner,
            row = ::removed,
        )
    }

    /** One of them, also if it is not in the list. */
    internal suspend fun removedWith(id: String): Removed? = db.use {
        one("SELECT * FROM key_copies WHERE app IS NULL AND id = ?", id, row = ::removed)
    }

    private fun removed(row: ResultSet) =
        Removed(
            row.getString("id"),
            row.getString("app_name"),
            row.getString("repository"),
            row.getString("owner"),
            row.getLong("removed_at"),
            row.getString("removed_by").orEmpty(),
        )

    internal suspend fun file(removed: Removed): String =
        db.use {
                rows(
                    """app IS NULL AND (app_id, app_since) IN
                    (SELECT app_id, app_since FROM key_copies WHERE id = ?)""",
                    removed.id,
                )
            }
            .let(::file)

    internal suspend fun shown(removed: Removed) =
        RemovedKeys(
            removed.id,
            removed.name,
            removed.at,
            removed.by,
            db.use {
                    rows(
                        """app IS NULL AND (app_id, app_since) IN
                        (SELECT app_id, app_since FROM key_copies WHERE id = ?)""",
                        removed.id,
                    )
                }
                .map(::shown),
        )

    private class Copy(val app: String, val content: String, val who: String, val at: Long) {
        constructor(
            r: ResultSet
        ) : this(
            r.getString("app_name"),
            r.getString("content"),
            r.getString("who"),
            r.getLong("created_at"),
        )
    }

    /** @param which never from outside */
    private fun Transaction.rows(which: String, value: String): List<Copy> =
        query(
            "SELECT * FROM key_copies WHERE $which ORDER BY created_at DESC, id LIMIT ${2 * MAX_COPIES}",
            value,
            row = ::Copy,
        )

    private fun shown(copy: Copy) = KeyCopy(copy.at, copy.who, publicKeys(copy.content))

    private fun file(copies: List<Copy>): String =
        if (copies.isEmpty()) ""
        else
            copies.joinToString(
                "\n",
                prefix =
                    "# The encrypted keys of ${copies.first().app.printable()}, ${copies.size} copies, the newest one first.\n" +
                        "# Open them with: overdub key restore\n\n",
            ) {
                "# Added on ${Instant.ofEpochMilli(it.at).atZone(ZoneOffset.UTC).toLocalDate()} by ${it.who}\n${it.content}"
            }

    internal companion object {
        const val MAX_COPIES = 20
        private const val PAGE = 1_000
        /** It says something only if there is no repository. */
        private const val OWNER = "CASE WHEN repository IS NULL THEN owner ELSE '' END"
        /** Two keys need about 1 KB. */
        const val MAX_SIZE = 16 * 1024
        private val KEPT = 30.days
        private const val FIRST_LINE = "overdub keys 1"
        private const val START = "-----BEGIN ENCRYPTED PRIVATE KEY-----"
        private val LINE =
            Regex(
                "$FIRST_LINE|key [12]|(public|checksum) [A-Za-z0-9+/]{1,200}={0,2}|" +
                    "[A-Za-z0-9+/]{1,64}={0,2}|$START|-----END ENCRYPTED PRIVATE KEY-----"
            )
        private val PUBLIC = Regex("public ([A-Za-z0-9+/]{87}=)")

        /** Without comments: whoever has a token could write there what the owner should do. */
        private fun checked(text: String): String {
            if (text.length > MAX_SIZE) throw Refused("That is too large.", 413)
            if ("BEGIN PRIVATE KEY" in text || "BEGIN EC PRIVATE KEY" in text)
                throw Refused(
                    "That is a private key that is not encrypted. It was not kept. Use `overdub key save`."
                )
            val lines = text.lines().map(String::trim).filterNot { it.isEmpty() || it[0] == '#' }
            if (
                lines.firstOrNull() != FIRST_LINE ||
                    lines.count { it == FIRST_LINE } != 1 ||
                    START !in lines ||
                    lines.any { !LINE.matches(it) }
            )
                throw Refused("That is not a file of `overdub key save`.")
            return lines.joinToString("\n", postfix = "\n")
        }

        private fun publicKeys(content: String) =
            PUBLIC.findAll(content).map { it.groupValues[1] }.toList()

        private fun String.printable() = map { if (it.isISOControl()) ' ' else it }.joinToString("")

        /** Before the app goes: its copies stay, and say whose they are. */
        internal fun Transaction.leaveKeys(app: String, who: String, time: Long) {
            run(
                """UPDATE key_copies SET app_name = (SELECT name FROM apps WHERE id = ?),
                repository = (SELECT repository FROM apps WHERE id = ?),
                removed_at = ?, removed_by = ? WHERE app = ?""",
                app,
                app,
                time,
                who.printable(),
                app,
            )
        }

        internal fun Transaction.forgetKeys(time: Long) {
            // an earlier server does not write down when it has disconnected an app
            run(
                "UPDATE key_copies SET removed_at = ? WHERE app IS NULL AND removed_at IS NULL",
                time,
            )
            run(
                "DELETE FROM key_copies WHERE app IS NULL AND removed_at < ?",
                time - KEPT.inWholeMilliseconds,
            )
        }
    }
}

/** For the command line. */
internal fun Route.keys(
    keys: KeyCopies,
    publisher: suspend RoutingContext.(Apps.Right) -> String,
) {
    route("/{app}/keys") {
        install(RequestBodyLimit) { bodyLimit { KeyCopies.MAX_SIZE.toLong() } }
        get {
            publisher(Apps.Right.KEEP_KEYS)
            call.respondKeys(keys.file(part("app")))
        }
        get("/claims") {
            publisher(Apps.Right.PUBLISH)
            call.respondText(keys.claims(part("app")))
        }
        post {
            val who = publisher(Apps.Right.KEEP_KEYS)
            keys.add(part("app"), call.receiveText(), who, byToken = true)
            call.respondText("The encrypted keys are stored.")
        }
    }
}

internal suspend fun ApplicationCall.respondKeys(file: String) {
    if (file.isEmpty()) throw Refused("There is no copy of the keys.", Apps.NOT_FOUND)
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header(
        HttpHeaders.ContentDisposition,
        ContentDisposition.Attachment.withParameter("filename", "overdub.keys").toString(),
    )
    respondText(file)
}
