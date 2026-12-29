package at.quickme.overdub.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.application.Application
import io.ktor.server.application.log
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.netty.channel.ChannelOption
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val SEND_BUFFER = 128 * 1024
private const val TIMEOUT = 20_000L

fun main() {
    val settings = Settings()
    val db = Database(settings.database)
    val http = HttpClient(Java) { install(HttpTimeout) { requestTimeoutMillis = TIMEOUT } }
    val auth = Auth(settings, db, http)
    val rollouts = Rollouts(db)
    val messages = Messages(settings, db)
    val signing = Signing(db, settings)
    val recent = RecentApks(File(System.getProperty("java.io.tmpdir"), "overdub-recent"))
    val tracks = Tracks(db, rollouts, signing, recent)
    val apps = Apps(db, Git(auth, http), rollouts, messages)
    embeddedServer(
            Netty,
            configure = { listen(settings.host, settings.port) },
        ) {
            overdub(
                settings,
                auth,
                apps,
                rollouts,
                tracks,
                signing,
                GitHubActions(settings.address),
            )
            every(20.seconds, "look at the rollouts") { rollouts.tick() }
            every(1.minutes, "clean up the tracks") { tracks.cleanUp() }
            every(5.seconds, "send the messages") { messages.send() }
        }
        .start(wait = true)
}

internal fun NettyApplicationEngine.Configuration.listen(host: String, port: Int) {
    connector {
        this.host = host
        this.port = port
    }
    // Linux would keep up to 4 MB for each device that loads slowly, and that counts as memory of
    // the container.
    configureBootstrap = { childOption(ChannelOption.SO_SNDBUF, SEND_BUFFER) }
    // between Ktor, which writes the answers, and Netty, which sends them
    channelPipelineConfig = { addBefore("http1", null, Answers()) }
}

/** Goes on after every error, or nobody would watch the rollouts any more. */
internal fun Application.every(time: Duration, what: String, action: suspend () -> Unit) = launch {
    while (true) {
        try {
            action()
        } catch (e: Throwable) {
            // only if the server ends: a timeout in the action is a CancellationException as well
            currentCoroutineContext().ensureActive()
            // the database may be gone for a moment; without memory, Java ends by itself
            log.warn("could not $what", e)
        }
        delay(time)
    }
}
