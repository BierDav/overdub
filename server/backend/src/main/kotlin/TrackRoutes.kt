package at.quickme.overdub.server

import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.TrackInfo
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val MAX_SETUP = 256L * 1024
private val COMMIT = Regex("[0-9a-f]{7,64}")
private val JSON = Json { encodeDefaults = false }

/**
 * What computers and jobs do with the tracks of branches. The branch is a parameter: it has `/`.
 */
internal fun Route.tracks(
    settings: Settings,
    tracks: Tracks,
    signing: Signing,
    uploads: Semaphore,
    publisher: suspend RoutingContext.(Apps.Right) -> String,
) {
    fun RoutingContext.query(name: String) = call.request.queryParameters[name].orEmpty()
    fun RoutingContext.change(): Change {
        val commit = query("commit")
        if (commit.isNotEmpty() && !COMMIT.matches(commit)) throw Refused("That is no commit.")
        return Change(query("branch"), query("title"), commit, query("changes") == "true")
    }
    fun RoutingContext.link(track: String) = "${settings.address}/${part("app")}/track/$track"
    route("/{app}/tracks") {
        get { json(tracks.all(part("app"), query("build"), query("name"))) }
        get("/base") {
            val base =
                uploads.turn({ publisher(Apps.Right.PUBLISH_TRACK) }) {
                    tracks.base(part("app"), query("branch"))
                }
            call.respondText(base?.toString() ?: throw Refused("There is no APK yet.", 404))
        }
        post("/apk") {
            val change = change()
            val difference =
                query("base").ifEmpty { null }?.let { Tracks.Difference(it, query("sha256")) }
            val track =
                uploads.turn({ publisher(Apps.Right.PUBLISH_TRACK) }) { who ->
                    withTimeoutOrNull(UPLOAD_TIME) {
                        tracks.uploadApk(
                            part("app"),
                            token(),
                            who,
                            change,
                            call.receiveChannel(),
                            difference,
                        )
                    } ?: throw Refused("The upload took too long.", 408)
                }
            call.respondText(link(track))
        }
        post("/updates") {
            val change = change()
            val track =
                uploads.turn({ publisher(Apps.Right.PUBLISH_TRACK) }) { who ->
                    val files =
                        withTimeoutOrNull(UPLOAD_TIME) { files(call.receiveChannel()) }
                            ?: throw Refused("The upload took too long.", 408)
                    tracks.uploadPatch(part("app"), token(), who, change, files)
                }
            call.respondText(link(track))
        }
        post("/pull") {
            publisher(Apps.Right.NAME_TRACK)
            val number = query("number").toIntOrNull() ?: 0
            call.respondText(
                link(tracks.name(part("app"), query("branch"), number, query("title")))
            )
        }
        post("/end") {
            publisher(Apps.Right.NAME_TRACK)
            val hasEnded = tracks.end(part("app"), query("branch"))
            call.respondText(if (hasEnded) "The track has ended." else "There is no such track.")
        }
    }
    route("/{app}/signing") {
        install(RequestBodyLimit) { bodyLimit { MAX_SETUP } }
        put {
            publisher(Apps.Right.SET_UP_TRACKS)
            val setup =
                try {
                    Json.decodeFromString<SigningSetup>(call.receiveText())
                } catch (_: SerializationException) {
                    // its message would contain the password
                    throw Refused("The setup is damaged.")
                }
            val replaces = query("replace") == "true"
            call.respondText(
                Json.encodeToString(signing.setUp(part("app"), token(), setup, replaces)),
                ContentType.Application.Json,
            )
        }
        post("/tokens") {
            publisher(Apps.Right.SET_UP_TRACKS)
            call.respondText(signing.token(part("app"), token(), query("name")))
        }
    }
}

/**
 * Behind the links in pull requests and chats. Android opens the app instead of the page, if it is
 * installed.
 */
internal fun Route.links(tracks: Tracks, rollouts: Rollouts) {
    get("/.well-known/assetlinks.json") {
        val links =
            tracks.links().map { (id, certificate) ->
                val colons = certificate.uppercase().chunked(2).joinToString(":")
                """{"relation":["delegate_permission/common.handle_all_urls"],"target":{"namespace":"android_app","package_name":"$id","sha256_cert_fingerprints":["$colons"]}}"""
            }
        call.respondText(links.joinToString(",", "[", "]"), ContentType.Application.Json)
    }
    get("/{app}/track/{track}") {
        val (name, id) = app(tracks)
        val track = part("track")
        val info =
            tracks.all(part("app"), name = track).firstOrNull()
                ?: throw Refused("There is no track $track.", 404)
        page(
            "${info.label} · $name",
            info.about(),
            if (info.endedAt == null) "overdub://$id/track/${info.name}" else null,
            tracks.mainApk(part("app")) != null,
        )
    }
    get("/{app}/dev") {
        val (name, id) = app(tracks)
        page(
            "Live preview · $name",
            listOf("The code of a computer that runs overdub dev, in the installed app."),
            // the browser does not send what is behind #, so a script puts it there
            "overdub://$id/dev/",
            tracks.mainApk(part("app")) != null,
            script = "/dev-link.js",
        )
    }
    get("/dev-link.js") { call.respondText(DEV_LINK, ContentType.Application.JavaScript) }
    get("/{app}/main.apk") {
        val (id, size) =
            tracks.mainApk(part("app")) ?: throw Refused("There is no APK of Main yet.", 404)
        call.response.header(
            HttpHeaders.ContentDisposition,
            "attachment; filename=\"${part("app")}.apk\"",
        )
        sendApk(rollouts, id, size, ContentType("application", "vnd.android.package-archive"))
    }
}

private suspend fun RoutingContext.app(tracks: Tracks) =
    tracks.app(part("app")) ?: throw Refused("There is no such page.", 404)

private suspend fun RoutingContext.json(list: List<TrackInfo>) {
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.respondText(JSON.encodeToString(list), ContentType.Application.Json)
}

private val TIME = DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm 'UTC'", Locale.ENGLISH)

private fun TrackInfo.about(): List<String> =
    if (name == MAIN_TRACK) listOf("The version that everybody has.")
    else
        listOfNotNull(
            title.takeIf { it != label },
            "It has ended. The app offers Main.".takeIf { endedAt != null },
            commit.takeIf { it.isNotEmpty() }?.let { "Commit ${it.take(8)}" },
            "With changes that are not pushed".takeIf { changes },
            "From $machine, ${TIME.format(Instant.ofEpochMilli(updatedAt).atZone(ZoneOffset.UTC))}",
            apk?.let { "${(it.size + MB - 1) / MB} MB" },
        )

private const val DEV_LINK =
    """const open = document.querySelector('a.main')
const link = location.hash.slice(1)
if (/^[0-9a-f]{64}(\.[\w-]+){3}$/.test(link)) open.href += link
else open.remove()
"""

private const val MB = 1024L * 1024

private suspend fun RoutingContext.page(
    title: String,
    lines: List<String>,
    open: String?,
    hasMain: Boolean,
    script: String? = null,
) {
    fun text(value: String) =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    val buttons =
        listOfNotNull(
            open?.let { "<a class=\"main\" href=\"${text(it)}\">Open in app</a>" },
            "<a href=\"/${text(part("app"))}/main.apk\">Install Main</a>".takeIf { hasMain },
        )
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.respondText(
        """<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><meta name="robots" content="noindex">
<title>${text(title)}</title><style>
:root { color-scheme: light dark; --ink: #1c1a17; --soft: #6b655c; --paper: #fffdf8; --line: #d9d2c5 }
@media (prefers-color-scheme: dark) { :root { --ink: #f3efe7; --soft: #a8a195; --paper: #1a1815; --line: #45403a } }
body { margin: 0; background: var(--paper); color: var(--ink); font: 17px/1.5 system-ui, sans-serif }
main { max-width: 28rem; margin: 0 auto; padding: 3rem 1.25rem }
h1 { font-size: 1.5rem; line-height: 1.25; margin: 0 0 1rem; overflow-wrap: anywhere }
p { color: var(--soft); margin: .25rem 0; overflow-wrap: anywhere }
nav { display: grid; gap: .75rem; margin: 2rem 0 }
a { display: block; padding: .8rem 1rem; border: 1px solid var(--line); border-radius: .6rem; color: inherit; text-align: center; text-decoration: none }
a.main { background: var(--ink); color: var(--paper); border-color: var(--ink) }
</style></head><body><main><h1>${text(title)}</h1>
${lines.joinToString("\n") { "<p>${text(it)}</p>" }}
<nav>${buttons.joinToString("\n")}</nav>
${if (hasMain) "<p>Does a build crash as soon as it starts? Install Main over it. Your data stays, but Main can only read it if this build has not changed the database.</p>" else ""}
</main>${script?.let { "<script src=\"$it\"></script>" }.orEmpty()}</body></html>""",
        ContentType.Text.Html,
    )
}
