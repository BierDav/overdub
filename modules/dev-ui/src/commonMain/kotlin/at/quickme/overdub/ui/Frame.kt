package at.quickme.overdub.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.dev.*
import at.quickme.overdub.dev.DevPhase.*

/** Expose a shortcut in a development menu, including on remotes without a Menu key. */
val LocalOpenOverdubControls = staticCompositionLocalOf<(() -> Unit)?> { null }

internal val LocalDevDark = compositionLocalOf<Boolean?> { null }

@Composable
internal expect fun PlatformFrame(
    state: Controls,
    build: String,
    waitTrack: DevWaitTrack,
    tvMode: DevTvMode,
    modifier: Modifier,
    content: @Composable () -> Unit,
)

/**
 * Put around the root of an edge-to-edge development window. This must be the only live preview for
 * this process. A link opens review, never a connection.
 *
 * @param darkTheme whether the controls are dark. On a phone the status icons follow it too while
 *   the bar is below them, whatever color the app sets. Beside the rail in landscape the app
 *   decides.
 * @param connectAtStart whether the app connects to the computer that built it without a tap, once
 *   in every process. Never to a link or another saved server. A stop lasts until the next start.
 */
@Composable
fun OverdubDevFrame(
    host: OverdubHost,
    modifier: Modifier = Modifier,
    incomingLink: String? = null,
    onLinkHandled: () -> Unit = {},
    waitTrack: DevWaitTrack = DevWaitTrack.Ticks,
    darkTheme: Boolean = isSystemInDarkTheme(),
    tvMode: DevTvMode = DevTvMode.Overlay,
    connectAtStart: Boolean = false,
    content: @Composable () -> Unit,
) {
    val servers = rememberServers(host.devServer ?: host.hostId)
    val state =
        remember(host, servers) {
            Controls(servers, host.devServer, processStart.takeIf { connectAtStart })
        }
    val selected = servers.active
    val visibleLink = incomingLink.takeUnless { tvMode == DevTvMode.Hidden }
    LaunchedEffect(visibleLink) {
        if (visibleLink != null) {
            state.review(visibleLink, "")
            onLinkHandled()
        }
    }
    val open = remember(state) { state::open }
    CompositionLocalProvider(
        LocalDevDark provides darkTheme,
        LocalOpenOverdubControls provides open,
    ) {
        PlatformFrame(state, host.hostId, waitTrack, tvMode, modifier) {
            OverdubDevSession(
                host,
                selected?.key,
                state.held,
                onActivity = {
                    if (servers.active == selected) state.receive(it)
                },
                content = content,
            )
        }
    }
}

internal enum class Page {
    Closed,
    Session,
    Servers,
    Add,
    Trust,
    Connect,
    Forget,
    Stop,
    Details,
}

/** The name of the server whose key the build contains. */
internal const val BUILD_COMPUTER = "Build computer"

/**
 * The start of the process, which counts once. A new window or activity does not undo a stop. A
 * save can also replace the frame itself. If it connected again then, the same save would come back
 * and replace it again, without an end.
 */
internal class Start {
    private var isOver = false

    fun isFirst() = !isOver.also { isOver = true }
}

private val processStart = Start()

@Stable
internal class Controls(
    val servers: DevServers,
    val builtIn: String?,
    start: Start? = null,
) {
    var page by mutableStateOf(Page.Closed)
    var removing by mutableStateOf<Server?>(null)
    var invalid by mutableStateOf(false)
    var held by mutableStateOf(false)
        private set

    var preview by mutableStateOf(false)
        private set

    private var current by mutableStateOf(DevActivity(OFF))

    init {
        if (
            builtIn != null && start?.isFirst() == true && servers.review(builtIn, BUILD_COMPUTER)
        ) {
            page = Page.Connect
            servers.pending?.let(::connect)
        }
    }

    val activity
        get() = if (held) DevActivity(PAUSED) else current

    val detail
        get() =
            when (activity.phase) {
                CRASHED -> "No working UI"
                OFF,
                BASE_RESTORED,
                UNAVAILABLE -> "Installed app"
                DISCONNECTED,
                REFUSED,
                NEEDS_BUILD,
                BUILD_FAILED -> if (preview) "Last preview" else "Installed app"
                LIVE,
                APPLIED,
                RESTARTED -> if (activity.reason != null) "Not all of it" else source
                else -> source
            }

    private val source
        get() = servers.active?.name ?: "Installed app"

    fun receive(event: DevActivity) {
        when (event.phase) {
            OFF,
            BASE_RESTORED,
            CRASHED -> {
                preview = false
                held = false
            }
            RESTORED -> {
                preview = true
                held = false
            }
            LIVE,
            APPLIED,
            RESTARTED -> preview = true
            else -> Unit
        }
        current = event
    }

    fun open() {
        servers.cancel()
        page = if (servers.active == null) Page.Servers else Page.Session
    }

    fun back() {
        servers.cancel()
        invalid = false
        page =
            when (page) {
                Page.Session,
                Page.Closed -> Page.Closed
                Page.Servers -> if (servers.active == null) Page.Closed else Page.Session
                Page.Add,
                Page.Trust,
                Page.Connect,
                Page.Forget -> Page.Servers
                Page.Details,
                Page.Stop -> Page.Session
            }
    }

    fun close() {
        page = Page.Closed
        servers.cancel()
        invalid = false
    }

    // Only connectAtStart and an explicit tap in the server list start the embedded checkout
    // directly. Switching an active preview and opening a link always go through review.
    fun choose(key: String, name: String) {
        if (page != Page.Servers) return
        review(key, name)
        if (key == builtIn && servers.active == null) servers.pending?.let(::connect)
    }

    fun review(link: String, label: String) {
        invalid = !servers.review(link, label)
        val server = servers.pending
        page =
            when {
                server == null -> Page.Add
                servers.known(server) || (server.computer.isEmpty() && server.key == builtIn) ->
                    Page.Connect
                else -> Page.Trust
            }
    }

    // An incoming link can replace a pending server while the old button is fading out.
    fun approve(server: Server) {
        if (page == Page.Trust && servers.pending == server) page = Page.Connect
    }

    fun connect(server: Server) {
        if (page != Page.Connect || servers.pending != server) return
        if (server.key != servers.active?.key) {
            held = false
            preview = false
            current = DevActivity(CONNECTING)
        }
        servers.connect()
        close()
    }

    fun stop() {
        servers.stop()
        receive(DevActivity(OFF))
        close()
    }

    fun toggleSnapshot() {
        held = !held
        if (!held) current = DevActivity(LIVE)
        close()
    }
}
