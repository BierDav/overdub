package at.quickme.overdub.ui

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.*
import at.quickme.overdub.dev.DevPhase.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DevSheet(state: Controls, build: String, showStatus: Boolean = false) {
    val colors = sheetColors()
    MaterialTheme(colorScheme = colors, motionScheme = devMotion) {
        ModalBottomSheet(
            onDismissRequest = state::close,
            sheetState =
                rememberBottomSheetState(
                    SheetValue.Hidden,
                    setOf(SheetValue.Hidden, SheetValue.Expanded),
                ),
            containerColor = colors.surface,
            contentColor = colors.onSurface,
            scrimColor = Color(0x500a0818),
            shape = RoundedCornerShape(topStart = 23.dp, topEnd = 23.dp),
            dragHandle = null,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding()
                    .padding(start = 19.dp, end = 19.dp, bottom = 24.dp)
            ) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally)
                        .padding(top = 8.dp, bottom = 4.dp)
                        .size(36.dp, 4.dp)
                        .background(Color(0xffd9d9df), RoundedCornerShape(8.dp))
                )
                SheetHeader(state::close)
                if (showStatus && state.page == Page.Session)
                    Hint("${state.activity.phase.title} · ${state.detail}")
                AnimatedContent(
                    state.page,
                    transitionSpec = {
                        fadeIn(devMotion.defaultEffectsSpec()) togetherWith
                            fadeOut(devMotion.fastEffectsSpec())
                    },
                ) { page ->
                    ControlsPage(state, build, page)
                }
            }
        }
    }
}

@Composable
internal fun ControlsPage(state: Controls, build: String, page: Page) {
    Column(Modifier.fillMaxWidth()) {
        when (page) {
            Page.Servers -> Servers(state)
            Page.Add -> Add(state)
            Page.Trust,
            Page.Connect -> Approval(state, page == Page.Trust)
            Page.Session -> Session(state)
            Page.Details -> Details(state, build)
            Page.Stop -> {
                Title("Stop live preview?")
                Hint(
                    "The app will restart its UI with the original code. Changes to saved data and online accounts will remain."
                )
                Action("Return to installed app", Style.Danger, state::stop)
                Action("Keep preview", Style.Plain, state::open)
            }
            Page.Forget ->
                state.removing?.let { server ->
                    Title("Forget ${server.name}?")
                    Hint(
                        "You’ll need the link to add this checkout again. Other saved checkouts will stay."
                    )
                    Action("Forget server", Style.Danger) {
                        state.servers.forget(server)
                        state.page = Page.Servers
                    }
                    Action("Cancel", Style.Plain) { state.page = Page.Servers }
                }
            Page.Closed -> Unit
        }
    }
}

@Composable
private fun Servers(state: Controls) {
    val builtIn = state.builtIn
    val servers = state.servers
    val active = servers.active
    val empty = servers.saved.isEmpty()
    if (empty) {
        Title("Connect a dev server")
        Hint("Run this in your checkout on the computer that will send edits.")
        Code("overdub dev")
        Hint(
            if (builtIn.isNullOrEmpty())
                "Copy the preview link from the terminal, then add it here."
            else
                "Use the computer that built this app, or add a link from another checkout. The computer can run code with this app’s permissions."
        )
    } else {
        Title(if (active == null) "Dev servers" else "Switch dev server")
        Hint(
            if (active == null) "Choose a checkout to start a live preview."
            else "Changing checkouts restarts the app UI. Unsaved screen state may be lost."
        )
    }
    for ((index, server) in servers.saved.withIndex()) {
        if (index > 0) HorizontalDivider()
        val current = server.key == active?.key
        Item(
            RowIcon.Laptop,
            server.name,
            server.shortKey + if (current) " · Selected" else "",
            forget =
                if (current) null
                else
                    ({
                        state.removing = server
                        state.page = Page.Forget
                    }),
        ) {
            if (current) state.close() else state.choose(server.key, server.name)
        }
    }
    if (!builtIn.isNullOrEmpty() && servers.saved.none { it.key == builtIn }) {
        Action("Use the build computer", if (active == null) Style.Primary else Style.Secondary) {
            state.choose(builtIn, "Build computer")
        }
    }
    Action(
        "Add server link",
        if (empty && builtIn.isNullOrEmpty()) Style.Primary else Style.Secondary,
    ) {
        state.invalid = false
        state.page = Page.Add
    }
    if (active != null) Action("Keep ${active.name}", Style.Plain, state::close)
    else if (!empty) Hint("Tap a saved server to connect. Use its menu to forget it.", small = true)
}

@Composable
private fun Field(
    value: TextFieldState,
    placeholder: String,
    description: String,
) {
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        state = value,
        modifier =
            Modifier.fillMaxWidth()
                .padding(bottom = 9.dp)
                .focusOutline()
                .semantics { contentDescription = description }
                .border(1.dp, colors.onSurfaceVariant.copy(alpha = .6f), RoundedCornerShape(10.dp))
                .padding(13.dp),
        textStyle =
            LocalTextStyle.current.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = colors.onSurface,
            ),
        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
        cursorBrush = SolidColor(colors.primary),
        decorator = { input ->
            Box {
                if (value.text.isEmpty())
                    Text(
                        placeholder,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = colors.onSurfaceVariant,
                    )
                input()
            }
        },
    )
}

@Composable
private fun Add(state: Controls) {
    val link = remember { TextFieldState() }
    val name = remember { TextFieldState() }
    var rejected by remember { mutableStateOf("") }
    val invalid = state.invalid && link.text.toString() == rejected
    val clipboard = LocalClipboardManager.current
    Title("Add a dev server")
    Hint("Paste the link printed by overdub dev or shared by a teammate.")
    Field(link, "overdub://dev/…", "Server link")
    if (invalid)
        Text(
            "Invalid or incomplete link. Copy the full link from the terminal.",
            Modifier.padding(bottom = 12.dp),
            color = MaterialTheme.colorScheme.error,
        )
    if (link.text.isNotBlank() && !link.text.startsWith("https://") && !invalid)
        Field(name, "Server name (optional)", "Server name")
    val paste = link.text.isBlank() || invalid
    Action(if (invalid) "Paste another link" else if (paste) "Paste link" else "Review server") {
        if (paste) link.setTextAndPlaceCursorAtEnd(clipboard.getText()?.text.orEmpty())
        rejected = link.text.toString()
        state.review(rejected, name.text.toString())
    }
    Action("Cancel", Style.Plain) { state.page = Page.Servers }
}

@Composable
private fun Approval(state: Controls, trust: Boolean) {
    val pending = state.servers.pending ?: return
    val signed = pending.computer.isNotEmpty()
    val switching = state.servers.active != null && pending.key != state.servers.active?.key
    Title(
        when {
            trust && signed -> "Trust this computer?"
            trust -> "Check the server key"
            switching -> "Switch to ${pending.name}?"
            else -> "Start live preview?"
        }
    )
    val instruction =
        if (trust)
            " Only continue if the ${if(signed) "code" else "full key"} below matches the one in the owner’s terminal."
        else ""
    Hint(
        "${pending.name} can run code with this app’s permissions and access its data.$instruction"
    )
    Code(pending.identity, large = signed)
    if (signed && trust)
        Hint(
            "Trust applies to other checkouts on this computer too. You still choose when to connect.",
            small = true,
        )
    if (signed && !trust) Hint("Checkout key  ${pending.shortKey}", small = true)
    if (switching)
        Hint("Switching will end the current preview and can reset the UI.", small = true)
    if (trust) Action(if (signed) "Trust computer" else "Key matches") { state.approve(pending) }
    else
        Action(
            "Connect to ${pending.name}",
            if (switching && state.preview) Style.Danger else Style.Primary,
        ) {
            state.connect(pending)
        }
    Action(if (trust) "Don’t trust" else "Cancel", Style.Plain, state::open)
}

@Composable
private fun Session(state: Controls) {
    val server = state.servers.active ?: return
    val phase = state.activity.phase
    val name = server.name
    val switch = { state.page = Page.Servers }
    when (phase) {
        CONNECTING -> {
            Hint("Make sure overdub dev is running in the selected checkout.")
            Action("Cancel connection", Style.Secondary, state::stop)
            return
        }
        PAUSED -> {
            Hint("New saves won’t appear until you resume. Closing the app discards this snapshot.")
            Action("Resume live preview", onClick = state::toggleSnapshot)
            Action("Return to installed app", Style.DangerText) { state.page = Page.Stop }
            return
        }
        DISCONNECTED -> {
            Hint(
                "Check that overdub dev is running on $name. Edits resume automatically when the server is reachable."
            )
            Action("Switch server", Style.Secondary, switch)
        }
        BUILD_FAILED,
        NEEDS_BUILD,
        REFUSED,
        UNAVAILABLE,
        BASE_RESTORED,
        RESTORED,
        CRASHED -> {
            Hint(
                when (phase) {
                    BUILD_FAILED ->
                        if (state.activity.reason == null)
                            "Check the build output on $name. Fix the error and save again."
                        else "Fix the error and save again."
                    NEEDS_BUILD ->
                        "Build and install the app again, or undo the incompatible change and save."
                    REFUSED ->
                        "Overdub couldn’t apply the last edit. Check the app log, then save again."
                    UNAVAILABLE -> "Check this device’s network permissions and the app log."
                    BASE_RESTORED -> "The last edit crashed. Fix the issue and save again."
                    RESTORED -> "Fix the crashing edit and save again to continue."
                    else -> "Recovery failed. Stop the preview and reopen the app."
                }
            )
            state.activity.reason?.let { Code(it.take(2000)) }
            Action("Switch server", Style.Secondary, switch)
        }
        else -> {
            if (phase == WAITING) Hint("Save a source change to preview it here.")
            if (phase == LIVE || phase == APPLIED || phase == RESTARTED) {
                state.activity.reason?.let { Hint(it.take(500)) }
                Item(
                    RowIcon.Camera,
                    "Take snapshot",
                    "Hold this edit until you resume",
                    onClick = state::toggleSnapshot,
                )
                HorizontalDivider()
            }
            val count = state.servers.saved.size
            Item(
                RowIcon.Laptop,
                "Switch server",
                if (count == 1) "1 saved checkout" else "$count saved checkouts",
                onClick = switch,
            )
            HorizontalDivider()
            Item(RowIcon.Link, "Session details", "Build and server identity") {
                state.page = Page.Details
            }
        }
    }
    Action(if (state.preview) "Stop preview" else "Disconnect", Style.DangerText) {
        if (state.preview) state.page = Page.Stop else state.stop()
    }
}

@Composable
private fun Details(state: Controls, build: String) {
    Title("Session details")
    Hint("Installed build")
    Code(build)
    state.servers.active?.let {
        Hint("Checkout public key")
        Code(it.key)
        if (it.computer.isNotEmpty()) {
            Hint("Computer fingerprint")
            Code(it.identity, large = true)
        }
    }
    Action("Back to controls", Style.Secondary, state::open)
}
