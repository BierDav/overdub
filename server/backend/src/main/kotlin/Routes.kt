package at.quickme.overdub.server

import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.apkFeed
import at.quickme.overdub.console.AppSettings
import at.quickme.overdub.console.Name
import at.quickme.overdub.console.NewToken
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Problem
import at.quickme.overdub.console.Rollout
import at.quickme.overdub.console.Seen
import at.quickme.overdub.console.Session
import at.quickme.overdub.console.State
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.http.content.staticResources
import io.ktor.server.http.content.suppressCompression
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.CompressionConfig
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.exhausted
import io.ktor.utils.io.readFully
import io.ktor.utils.io.readInt
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.writeFully
import java.io.EOFException
import java.sql.SQLTransientConnectionException
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json

private const val SESSION = "overdub_session"
private const val SIGN_IN = "overdub_sign_in"
private const val ATTEMPT_SECONDS = 600
private const val MAX_UPLOAD = 64 * 1024 * 1024
/** The console sends only some lines, also to sign in, when nobody knows yet who it is. */
private const val MAX_JSON = 64L * 1024
private const val PIECE = 64 * 1024
private const val MAX_FILES = 1_000
private const val UPLOADS = 2
internal val UPLOAD_TIME = 10.minutes

fun Application.overdub(
    settings: Settings,
    auth: Auth,
    apps: Apps,
    rollouts: Rollouts,
    tracks: Tracks,
    signing: Signing,
    actions: GitHubActions,
) {
    val uploads = Semaphore(UPLOADS)
    install(ContentNegotiation) { json() }
    // It would unpack requests as well, and some kilobytes can become gigabytes.
    install(Compression) { mode = CompressionConfig.Mode.CompressResponse }
    install(Headers)
    install(StatusPages) {
        suspend fun refuse(call: ApplicationCall, code: Int, text: String) {
            val status = HttpStatusCode.fromValue(code)
            if (status == HttpStatusCode.ServiceUnavailable)
                call.response.header(HttpHeaders.RetryAfter, "60")
            // the command line and the apps want a line of text
            if (call.request.local.uri.startsWith("/api/")) call.respond(status, Problem(text))
            else call.respondText(text, status = status)
        }
        exception<Refused> { call, e -> refuse(call, e.status, e.message.orEmpty()) }
        exception<SQLTransientConnectionException> { call, _ ->
            refuse(call, 503, "The database does not answer. Try it again.")
        }
        exception<PayloadTooLargeException> { call, _ ->
            call.respond(HttpStatusCode.PayloadTooLarge, Problem("That is too large."))
        }
    }
    routing {
        get("/health") {
            if (rollouts.isHealthy()) call.respondText("ok")
            else call.respondText("no database", status = HttpStatusCode.ServiceUnavailable)
        }
        route("/api") {
            install(RequestBodyLimit) { bodyLimit { MAX_JSON } }
            session(settings, auth)
            console(auth, apps, rollouts, tracks)
        }
        route("/{app}/{build}") { devices(rollouts) { part("build").takeIf(Git.BUILD::matches) } }
        route("/{app}/apk/{package}/{channel}") {
            devices(rollouts) {
                runCatching { apkFeed(part("package"), part("channel")) }.getOrNull()
            }
        }
        route("/{app}/track/{track}/{build}") {
            devices(rollouts, { part("track") }) { part("build").takeIf(Git.BUILD::matches) }
        }
        suspend fun RoutingContext.publisher(right: Apps.Right = Apps.Right.PUBLISH): String =
            apps.publisher(part("app"), token(), actions, right)
        tracks(settings, tracks, signing, uploads) { publisher(it) }
        links(tracks, rollouts)
        releases(rollouts.releases) { publisher(it) }
        keys(apps.keys) { publisher(it) }
        post("/{app}/apk") {
            val rollout =
                uploads.turn({ publisher() }) { who ->
                    withTimeoutOrNull(UPLOAD_TIME) {
                        rollouts.uploadApk(part("app"), who, call.receiveChannel())
                    } ?: throw Refused("The upload took too long.", 408)
                }
            call.respondText(
                "“${rollout.title}” goes out: ${settings.address}/#/rollouts/${rollout.id}"
            )
        }
        suspend fun RoutingContext.publish(withdrawal: Withdrawal? = null): Rollout {
            val title = call.request.queryParameters["title"].orEmpty()
            return uploads.turn({ publisher() }) { who ->
                val files =
                    withTimeoutOrNull(UPLOAD_TIME) { files(call.receiveChannel()) }
                        ?: throw Refused("The upload took too long.", 408)
                rollouts.publish(part("app"), title, files, who, withdrawal = withdrawal)
            }
        }
        get("/{app}/rollouts/last") {
            publisher()
            call.respondText("${rollouts.last(part("app"))}")
        }
        // a path of its own, so that a server from before refuses it and does not begin with 1 %
        post("/{app}/withdrawals") {
            val leavesOthers = call.request.queryParameters["others"] == "stay"
            val rollout = publish(Withdrawal(leavesOthers))
            val others = rollouts.withUpdates(rollout.app)
            val note =
                if (others.isEmpty()) "" else "\nThese builds keep their updates: ${shown(others)}"
            call.respondText(
                "“${rollout.title}” is for everybody: ${settings.address}/#/rollouts/${rollout.id}$note"
            )
        }
        post("/{app}/rollouts") {
            val rollout = publish()
            val before =
                rollouts.all(rollout.app).drop(1).find {
                    it.state != State.UNDONE && it.reason == null
                }
            // easy to forget, and later it is too late
            val isWithdrawal = Json.encodeToString(before?.plan) == AT_ONCE
            val note =
                if (before == null || isWithdrawal || rollout.undo != "") ""
                else
                    "\nTaking it back returns to the app as it was shipped, also without “${before.title}”. To return to that one, publish with --before."
            call.respondText(
                "“${rollout.title}” goes out: ${settings.address}/#/rollouts/${rollout.id}$note"
            )
        }
        staticResources("/", "console") { enableAutoHeadResponse() }
    }
}

/**
 * Each upload may take a lot of memory, so the others wait. Meanwhile somebody may have revoked the
 * token, and then it must not keep the place from its owner: [check] runs again.
 */
internal suspend fun <T> Semaphore.turn(
    check: suspend () -> String,
    action: suspend (String) -> T,
): T {
    check()
    return withPermit { action(check()) }
}

internal fun RoutingContext.token(): String =
    call.request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ")?.trim()
        ?: throw Refused("A token is missing.", 401)

/** The same paths as in a folder of `overdub publish`, see `Updates.check`. */
private fun Route.devices(
    rollouts: Rollouts,
    track: RoutingContext.() -> String = { MAIN_TRACK },
    target: RoutingContext.() -> String?,
) {
    get("latest") { call.respondText(Report.ASK) }
    post("check-in") {
        val body = call.receiveChannel().readRemaining(Report.MAX_SIZE + 1L).readByteArray()
        val report = if (body.size > Report.MAX_SIZE) null else Report.parse(body.decodeToString())
        val build = target()
        if (report == null || build == null) throw Refused("That is no check-in.")
        call.respondText(
            rollouts.checkIn(part("app"), build, report, track())
                ?: throw Refused("There is no app ${part("app")}.", 404)
        )
    }
    get("{file}") {
        val build = target() ?: throw Refused("Invalid build.", 404)
        if (build.startsWith("apk/") && part("file").endsWith(".apk")) {
            val (id, size) =
                rollouts.apks.find(part("app"), build, part("file"))
                    ?: throw Refused("Unknown APK.", 404)
            sendApk(rollouts, id, size)
            return@get
        }
        val isThere =
            rollouts.send(part("app"), build, part("file")) { file ->
                // its name is a hash of what is in it
                call.response.header(
                    HttpHeaders.CacheControl,
                    "public, max-age=31536000, immutable",
                )
                // it would need as much memory again for every device
                call.suppressCompression()
                var sent: Deferred<Unit>? = null
                // respondBytes would copy all of it for every device
                call.respondBytesWriter(
                    ContentType.Application.OctetStream,
                    contentLength = file.size.toLong(),
                ) {
                    sent = Answers.sent(call.pipelineCall.engineCall)
                    for (start in file.indices step PIECE) writeFully(
                        file,
                        start,
                        minOf(start + PIECE, file.size),
                    )
                }
                sent?.await()
            }
        if (!isThere) call.respond(HttpStatusCode.NotFound)
    }
}

internal suspend fun RoutingContext.sendApk(
    rollouts: Rollouts,
    id: String,
    size: Long,
    type: ContentType = ContentType.Application.OctetStream,
) {
    call.suppressCompression()
    rollouts.apks.download {
        call.respondBytesWriter(type, contentLength = size) {
            var sent = 0L
            var index = 0
            while (sent < size) {
                val bytes = rollouts.apks.chunk(id, index++)
                writeFully(bytes)
                sent += bytes.size
            }
        }
    }
}

private fun Route.session(settings: Settings, auth: Auth) {
    fun cookie(name: String, value: String, seconds: Int) =
        Cookie(
            name,
            value,
            path = "/",
            maxAge = seconds,
            httpOnly = true,
            secure = settings.address.startsWith("https:"),
            extensions = mapOf("SameSite" to "Lax"),
        )
    fun signedIn(value: String) = cookie(SESSION, value, Auth.SESSION.inWholeSeconds.toInt())
    get("/session") {
        val user = auth.user(call.cookie())
        call.respond(
            Session(
                name = user?.name,
                accounts =
                    user?.accounts.orEmpty().map {
                        "${it.host.substringAfter("//")}/${it.login.orEmpty()}"
                    },
                provider = settings.provider?.name,
            )
        )
    }
    get("/auth/login") {
        val (address, attempt) = auth.begin()
        call.response.cookies.append(cookie(SIGN_IN, attempt, ATTEMPT_SECONDS))
        call.respondRedirect(address)
    }
    get("/auth/callback") {
        val query = call.request.queryParameters
        try {
            val session =
                auth.finish(
                    query["code"]
                        ?: throw Refused(
                            query["error_description"] ?: "The sign-in did not work.",
                            401,
                        ),
                    query["state"].orEmpty(),
                    call.request.cookies[SIGN_IN].orEmpty(),
                )
            call.response.cookies.append(cookie(SIGN_IN, "", 0))
            call.response.cookies.append(signedIn(session))
            call.respondRedirect("/")
        } catch (e: Refused) {
            call.respondRedirect("/#/problem/" + e.message.orEmpty().encoded().replace("+", "%20"))
        }
    }
    post("/auth/token") {
        call.response.cookies.append(signedIn(auth.admin(call.receive<Name>().name)))
        call.respond(HttpStatusCode.NoContent)
    }
    post("/auth/code") { call.respond(Name(auth.another(user(auth)))) }
    post("/auth/logout") {
        auth.close(call.cookie())
        call.response.cookies.append(cookie(SESSION, "", 0))
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun Route.console(auth: Auth, apps: Apps, rollouts: Rollouts, tracks: Tracks) {
    get("/repositories") {
        val user = user(auth)
        val connected = apps.all(user, call.cookie()).associate { it.repository to it.id }
        val found = apps.git.repositories(user, call.cookie())
        call.respond(found.copy(list = found.list.map { it.copy(app = connected[it.id]) }))
    }
    get("/apps") { call.respond(apps.all(user(auth), call.cookie())) }
    post("/apps") {
        call.respond(apps.connect(user(auth), call.cookie(), call.receive<AppSettings>()))
    }
    route("/apps/{app}") {
        get { call.respond(apps.one(user(auth), call.cookie(), part("app"))) }
        put {
            call.respond(
                apps.change(user(auth), call.cookie(), part("app"), call.receive<AppSettings>())
            )
        }
        delete {
            apps.remove(user(auth), call.cookie(), part("app"))
            call.respond(HttpStatusCode.NoContent)
        }
        post("/sync") {
            apps.check(user(auth), call.cookie(), part("app"))
            apps.sync(user(auth), call.cookie(), part("app"))
            call.respond(apps.one(user(auth), call.cookie(), part("app")))
        }
        post("/message") {
            apps.message(user(auth), call.cookie(), part("app"))
            call.respond(HttpStatusCode.NoContent)
        }
        post("/tokens") {
            val wish = call.receive<NewToken>()
            call.respond(Name(apps.token(user(auth), call.cookie(), part("app"), wish.name)))
        }
        delete("/tracks/{track}") {
            apps.check(user(auth), call.cookie(), part("app"))
            tracks.end(part("app"), part("track"))
            call.respond(HttpStatusCode.NoContent)
        }
        get("/keys") {
            apps.check(user(auth), call.cookie(), part("app"))
            call.respondKeys(apps.keys.file(part("app")))
        }
        post("/keys") {
            val user = user(auth)
            apps.check(user, call.cookie(), part("app"))
            apps.keys.add(part("app"), call.receive<Name>().name, user.name, byToken = false)
            call.respond(HttpStatusCode.NoContent)
        }
        delete("/tokens") {
            apps.revokeAll(user(auth), call.cookie(), part("app"))
            call.respond(HttpStatusCode.NoContent)
        }
        delete("/tokens/{token}") {
            apps.revoke(user(auth), call.cookie(), part("app"), part("token"))
            call.respond(HttpStatusCode.NoContent)
        }
    }
    get("/removed-keys") { call.respond(apps.removedKeys(user(auth), call.cookie())) }
    get("/removed-keys/{id}") {
        call.respondKeys(apps.removedKeys(user(auth), call.cookie(), part("id")))
    }
    route("/rollouts/{rollout}") {
        suspend fun RoutingContext.allowed(): User {
            val user = user(auth)
            val app =
                rollouts.rollout(part("rollout"))?.app
                    ?: throw Refused("There is no such rollout.", 404)
            apps.check(user, call.cookie(), app)
            return user
        }
        get {
            allowed()
            call.respond(checkNotNull(rollouts.rollout(part("rollout"))))
        }
        put("/plan") {
            call.respond(rollouts.plan(part("rollout"), call.receive<Plan>(), allowed().name))
        }
        post("/{action}") {
            // only to resume and to go on, see Seen. What is no JSON has seen nothing.
            val seen = runCatching { Json.decodeFromString<Seen>(call.receiveText()) }.getOrNull()
            call.respond(rollouts.act(part("rollout"), part("action"), allowed().name, seen))
        }
    }
}

/** The browser sends a cookie, the console as an app of its own a header. */
private fun ApplicationCall.cookie(): String? =
    request.cookies[SESSION] ?: request.header("X-Overdub-Session")

private suspend fun RoutingContext.user(auth: Auth): User =
    auth.user(call.cookie()) ?: throw Refused("Sign in first.", 401)

internal fun RoutingContext.part(name: String): String = call.parameters[name].orEmpty()

/**
 * The number of files, then each with its size before it, see `DeploymentServer` in the command
 * line tool. Without the number, an upload that ends between two files would look complete.
 */
internal suspend fun files(body: ByteReadChannel): List<ByteArray> =
    try {
        val number = body.readInt()
        if (number !in 1..MAX_FILES) throw Refused("The upload is damaged.")
        var left = MAX_UPLOAD
        val files = ArrayList<ByteArray>()
        repeat(number) {
            val size = body.readInt()
            if (size < 1) throw Refused("The upload is damaged.")
            if (size > left) throw Refused("These updates are too large.", 413)
            left -= size
            files += arriving(body, size)
        }
        if (!body.exhausted()) throw Refused("The upload is damaged.")
        files
    } catch (e: EOFException) {
        throw Refused("The upload is damaged.", cause = e)
    }

/** Grows with what arrives, so a large [size] alone takes no memory. */
internal suspend fun arriving(body: ByteReadChannel, size: Int): ByteArray {
    var file = ByteArray(minOf(size, PIECE))
    body.readFully(file)
    while (file.size < size) {
        val start = file.size
        file = file.copyOf(minOf(size, start * 2))
        body.readFully(file, start, file.size)
    }
    return file
}

private val Headers =
    createApplicationPlugin("Headers") {
        onCall { call ->
            with(call.response) {
                // The console is WebAssembly. Nobody else may show it in a frame.
                header(
                    "Content-Security-Policy",
                    "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'",
                )
                header("X-Content-Type-Options", "nosniff")
                header("Referrer-Policy", "no-referrer")
                header(
                    "Strict-Transport-Security",
                    "max-age=31536000",
                )
            }
            val path = call.request.local.uri
            if (path.startsWith("/api/")) call.response.header(HttpHeaders.CacheControl, "no-store")
            else if (path.count { it == '/' } == 1)
                call.response.header(HttpHeaders.CacheControl, "no-cache")
        }
    }
