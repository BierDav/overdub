package at.quickme.overdub.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route

private const val MAX_RELEASE = 32L * 1024 * 1024
private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,99}")

/**
 * What `overdub share --live` compares the code with, for the last releases of Main. The server
 * does not look into it.
 */
internal class KeptReleases(private val db: Database, private val now: () -> Long) {
    suspend fun keep(app: String, name: String, files: ByteArray) {
        if (!NAME.matches(name)) throw Refused("That is no name of a release.")
        if (files.isEmpty()) throw Refused("The release has no files.")
        db.use {
            run(
                """INSERT INTO release_files (app, name, content, created_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (app, name) DO UPDATE SET content = excluded.content, created_at = excluded.created_at""",
                app,
                name,
                files,
                now(),
            )
            for (old in names(app).drop(KEPT)) run(
                "DELETE FROM release_files WHERE app = ? AND name = ?",
                app,
                old,
            )
        }
    }

    suspend fun names(app: String): List<String> = db.use { names(app) }

    suspend fun files(app: String, name: String): ByteArray =
        db.use {
                query(
                    "SELECT content FROM release_files WHERE app = ? AND name = ?",
                    app,
                    name,
                ) {
                    it.getBytes(1)
                }
            }
            .firstOrNull() ?: throw Refused("There is no release $name.", Apps.NOT_FOUND)

    /** The newest one first. */
    private fun Transaction.names(app: String) =
        query(
            "SELECT name FROM release_files WHERE app = ? ORDER BY created_at DESC, name DESC",
            app,
        ) {
            it.getString(1)
        }

    private companion object {
        /** Somebody may not have opened the app for some days. */
        const val KEPT = 10
    }
}

/** They name all that is in the app, so they are not public. */
internal fun Route.releases(
    releases: KeptReleases,
    publisher: suspend RoutingContext.(Apps.Right) -> String,
) {
    route("/{app}/releases") {
        install(RequestBodyLimit) { bodyLimit { MAX_RELEASE } }
        get {
            publisher(Apps.Right.PUBLISH_TRACK)
            call.respondText(releases.names(part("app")).joinToString("\n"))
        }
        get("/{release}") {
            publisher(Apps.Right.PUBLISH_TRACK)
            val files = releases.files(part("app"), part("release"))
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondBytes(files, ContentType.Application.Zip)
        }
        put("/{release}") {
            publisher(Apps.Right.PUBLISH)
            releases.keep(part("app"), part("release"), call.receive<ByteArray>())
            call.respondText("Kept ${part("release")} for live previews.")
        }
    }
}
