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
import at.quickme.overdub.Module
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.PatchError
import at.quickme.overdub.RequiresNewBuild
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
    require(
        tools == null ||
            (tools.host === host && tools.key == server?.removePrefix("overdub://dev/"))
    )
    val status by rememberUpdatedState(onStatus)
    val observer by rememberUpdatedState(tools)
    var start by remember { mutableIntStateOf(0) }
    val reloader = rememberHotReloader(host) { start++ }
    val preview = remember(host) { Preview() }
    val rendered = Overdub.active
    DisposableEffect(preview) { onDispose { if (preview.restore()) observer?.restored() } }
    LaunchedEffect(reloader, server, tools) {
        if (server == null) {
            // The previous wrapper can have been disposed after this one composed.
            if (preview.restore() || rendered !== Overdub.active) start++
            status(DevStatus.STOPPED)
            return@LaunchedEffect
        }
        val publicKey = server.removePrefix("overdub://dev/")
        val problem =
            when {
                !isKey(publicKey) -> "\"$server\" is not the public key of a computer"
                else -> whyNoIroh()
            }
        if (problem != null) {
            status(DevStatus.REFUSED)
            println("[overdub] no hot reload: $problem")
            return@LaunchedEffect
        }
        status(DevStatus.CONNECTING)
        val computer = Computer(publicKey)
        val target =
            if (host.updateTarget == host.hostId) host.hostId
            else "${host.updateTarget}:${host.hostId}"
        try {
            var last = 0
            var result = DevStatus.CONNECTING
            var reported = result
            while (isActive) {
                val update =
                    withContext(Dispatchers.Default) {
                        computer.updateAfter(target, last, tools)
                    }
                // Losing the host or its build temporarily does not revoke the installed revision.
                val current =
                    when {
                        update == null -> DevStatus.DISCONNECTED
                        update.contentEquals(NEEDS_BUILD) -> {
                            // A known build can get a cached refusal. Wait for the next save.
                            last = computer.acknowledge(update)
                            tools?.refused("requires_build")
                            result = DevStatus.REQUIRES_NEW_BUILD
                            result
                        }
                        update.isEmpty() -> result
                        else -> {
                            try {
                                val module =
                                    withContext(Dispatchers.Default) { computer.load(update, host) }
                                if (module == null) {
                                    delay(RETRY)
                                    continue
                                }
                                preview.show(reloader, module, tools)
                                result = DevStatus.ACTIVE
                            } catch (e: PatchError) {
                                result =
                                    if (e is RequiresNewBuild) DevStatus.REQUIRES_NEW_BUILD
                                    else DevStatus.REFUSED
                                tools?.refused(
                                    if (e is RequiresNewBuild) "requires_build" else "refused"
                                )
                                println("[overdub] ${e.message}")
                            }
                            last = computer.acknowledge(update)
                            result
                        }
                    }
                if (reported != current) {
                    status(current)
                    reported = current
                }
                if (update == null) delay(RETRY)
            }
        } finally {
            computer.close()
        }
    }
    key(start) { content() }
}

/** A preview belongs to the composition that started it, including across source switches. */
private class Preview {
    // The previous composition may still be showing its preview during composition.
    private var original: Module? = null
    private var showing: Module? = null

    suspend fun show(reloader: HotReloader, module: Module, tools: DevTools?) {
        if (showing == null) original = Overdub.active
        showing = module
        reloader.show(module) { restart -> tools?.installed(restart) }
    }

    fun restore(): Boolean {
        if (showing == null || Overdub.active !== showing) return false
        showing = null
        Overdub.uninstall(force = true)
        original?.let { Overdub.install(it) }
        return true
    }
}

private val NEEDS_BUILD = "!requires-new-build".encodeToByteArray()
private const val RETRY = 500L
