package at.quickme.overdub.dev

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost

/**
 * Put this around the UI of a debug build: while `overdub dev` runs, every saved change to the
 * source appears in the running app. It finds the computer over a cable, in the same network and
 * from anywhere else.
 *
 * It runs any code that [server] sends. Never ship it, see docs/proposals/hot-reload.md.
 *
 * @param server a trusted public key or the overdub://dev/ link printed by `overdub dev`. Defaults
 *   to the computer that built the app. A null value ends the preview.
 */
@Composable
fun OverdubDev(
    host: OverdubHost,
    server: String? = host.devServer,
    content: @Composable () -> Unit,
) {
    OverdubDev(host, server, {}, content)
}

/** What a project can show next to its choice of dev host. */
enum class DevStatus {
    STOPPED,
    CONNECTING,
    DISCONNECTED,
    ACTIVE,
    REQUIRES_NEW_BUILD,
    REFUSED,
}

/** Like [OverdubDev], with connection and compatibility feedback for the project's own UI. */
@Composable
fun OverdubDev(
    host: OverdubHost,
    server: String?,
    onStatus: (DevStatus) -> Unit,
    content: @Composable () -> Unit,
) {
    OverdubDev(host, server, onStatus, null, content)
}

/** Observe one explicitly selected development process. The application owns the tools lifetime. */
@Composable
fun OverdubDev(
    tools: DevTools,
    onStatus: (DevStatus) -> Unit = {},
    content: @Composable () -> Unit,
) {
    OverdubDev(tools.host, tools.key, onStatus, tools, content)
}

@Composable
fun OverdubDev(
    host: OverdubHost,
    server: String?,
    onStatus: (DevStatus) -> Unit,
    tools: DevTools?,
    content: @Composable () -> Unit,
) {
    DevContent(host, server, onStatus, tools, null, false, content)
}

/** A development UI can hold the running preview and observe every change, including recovery. */
@Composable
fun OverdubDevSession(
    host: OverdubHost,
    server: String?,
    paused: Boolean = false,
    onActivity: (DevActivity) -> Unit,
    content: @Composable () -> Unit,
) {
    DevContent(host, server, {}, null, onActivity, paused, content)
}

@Composable
private fun DevContent(
    host: OverdubHost,
    server: String?,
    onStatus: (DevStatus) -> Unit,
    tools: DevTools?,
    onActivity: ((DevActivity) -> Unit)?,
    paused: Boolean,
    content: @Composable () -> Unit,
) {
    val activity by rememberUpdatedState(onActivity)
    val hold by rememberUpdatedState(paused)
    require(
        tools == null ||
            (tools.host === host && tools.key == server?.removePrefix("overdub://dev/"))
    )
    val status by rememberUpdatedState(onStatus)
    val observer by rememberUpdatedState(tools)
    var start by remember { mutableIntStateOf(0) }
    val reloader = rememberHotReloader(host) { start++ }
    val rendered = Overdub.active
    // An update belongs to the composition that started it, including across source switches.
    DisposableEffect(reloader) { onDispose { if (reloader.restore()) observer?.restored() } }
    LaunchedEffect(reloader, server, tools) {
        if (server == null) {
            // The previous wrapper can have been disposed after this one composed.
            if (reloader.restore() || rendered !== Overdub.active) start++
            activity?.invoke(DevActivity(DevPhase.OFF))
            status(DevStatus.STOPPED)
            return@LaunchedEffect
        }
        // A selected checkout must never inherit another checkout's live preview.
        if (activity != null && reloader.restore()) start++
        val publicKey = server.removePrefix("overdub://dev/")
        val problem =
            when {
                !isKey(publicKey) -> "\"$server\" is not the public key of a computer"
                else -> whyNoIroh()
            }
        if (problem != null) {
            activity?.invoke(DevActivity(DevPhase.UNAVAILABLE, reason = problem))
            status(DevStatus.REFUSED)
            println("[overdub] no hot reload: $problem")
            return@LaunchedEffect
        }
        status(DevStatus.CONNECTING)
        activity?.invoke(DevActivity(DevPhase.CONNECTING))
        DevSession(
                host,
                publicKey,
                reloader,
                tools,
                { status(it) },
                if (onActivity == null) null else { event -> activity?.invoke(event) },
            )
            .run { hold }
    }
    key(start) { content() }
}
