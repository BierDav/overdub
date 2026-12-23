package at.quickme.overdub.dev

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.PatchError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Put this around the UI of a debug build: while `overdub dev` runs, every saved change to the
 * source appears in the running app.
 *
 * It runs any code that [server] sends. Never ship it, see docs/proposals/hot-reload.md.
 *
 * @param server from an Android device after `adb reverse tcp:4280 tcp:4280`, and from the iOS
 *   Simulator, this is the computer that runs `overdub dev`
 */
@Composable
fun OverdubDev(
    host: OverdubHost,
    server: String = "http://127.0.0.1:4280",
    content: @Composable () -> Unit,
) {
    var start by remember { mutableIntStateOf(0) }
    val reloader = rememberHotReloader(host) { start++ }
    LaunchedEffect(reloader, server) {
        var last = 0
        while (isActive) {
            val update =
                withContext(Dispatchers.Default) { fetch("$server/${host.hostId}?after=$last") }
            when {
                // no server there; it may start later
                update == null -> delay(RETRY)
                // nothing new, the server has waited for a while
                update.isEmpty() -> {}
                else -> {
                    last = update.contentHashCode()
                    try {
                        reloader.show(Overdub.parse(update, host))
                    } catch (e: PatchError) {
                        println("[overdub] ${e.message}")
                    }
                }
            }
        }
    }
    key(start) { content() }
}

private const val RETRY = 1000L

/** The body of the answer, null if there is no server. */
internal expect fun fetch(url: String): ByteArray?
