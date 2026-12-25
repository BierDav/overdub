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
 * source appears in the running app. It finds the computer over a cable, in the same network and
 * from anywhere else.
 *
 * It runs any code that [server] sends. Never ship it, see docs/proposals/hot-reload.md.
 *
 * @param server the public key of `overdub dev`. The Gradle plugin puts the one of the computer
 *   that builds the app into it.
 */
@Composable
fun OverdubDev(
    host: OverdubHost,
    server: String? = host.devServer,
    content: @Composable () -> Unit,
) {
    var start by remember { mutableIntStateOf(0) }
    val reloader = rememberHotReloader(host) { start++ }
    LaunchedEffect(reloader, server) {
        val problem =
            when {
                server == null -> "the app was built without the key of a computer"
                !isKey(server) -> "\"$server\" is not the public key of a computer"
                else -> whyNoIroh()
            }
        if (server == null || problem != null) {
            println("[overdub] no hot reload: $problem")
            return@LaunchedEffect
        }
        val computer = Computer(server)
        try {
            var last = 0
            while (isActive) {
                val update =
                    withContext(Dispatchers.Default) { computer.updateAfter(host.hostId, last) }
                when {
                    // nobody there; it may start later
                    update == null -> delay(RETRY)
                    // nothing new, the computer has waited for a while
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
        } finally {
            computer.close()
        }
    }
    key(start) { content() }
}

private const val RETRY = 500L
