package at.quickme.overdub.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.application.Application
import io.ktor.server.application.log
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val TIMEOUT = 20_000L

fun main() {
    val settings = Settings()
    val db = Database(settings.database)
    val http = HttpClient(Java) { install(HttpTimeout) { requestTimeoutMillis = TIMEOUT } }
    val auth = Auth(settings, db, http)
    val rollouts = Rollouts(db)
    val messages = Messages(settings, db)
    val apps = Apps(db, Git(auth, http), rollouts, messages)
    embeddedServer(Netty, port = settings.port, host = settings.host) {
            overdub(settings, auth, apps, rollouts, GitHubActions(settings.address))
            every(20.seconds, "look at the rollouts") { rollouts.tick() }
            every(5.seconds, "send the messages") { messages.send() }
        }
        .start(wait = true)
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
