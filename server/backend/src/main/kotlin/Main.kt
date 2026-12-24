package at.quickme.overdub.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

private const val TIMEOUT = 20_000L
private val LOOK_EVERY = 20.seconds

fun main() {
    val settings = Settings()
    val db = Database(settings.database)
    val http = HttpClient(Java) { install(HttpTimeout) { requestTimeoutMillis = TIMEOUT } }
    val auth = Auth(settings, db, http)
    val rollouts = Rollouts(db)
    val apps = Apps(db, Git(auth, http), rollouts)
    val log = LoggerFactory.getLogger("overdub")
    embeddedServer(Netty, port = settings.port, host = settings.host) {
            overdub(settings, auth, apps, rollouts, GitHubActions(settings.address))
            launch {
                while (true) {
                    try {
                        rollouts.tick()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // the database may be gone for a moment, and rollouts go on when it is back
                        log.warn("could not look at the rollouts", e)
                    }
                    delay(LOOK_EVERY)
                }
            }
        }
        .start(wait = true)
}
