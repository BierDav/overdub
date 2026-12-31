package at.quickme.overdub.console

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppScreen(client: Client, id: String, tab: String) = Page {
    val state by read(client, id) { app(id) }
    state?.failure?.let { Trouble(it) }
    if (state == null) Waiting()
    val app = state?.value ?: return@Page
    Title(app.name)
    KeyWarning(client, app, isInSettings = tab == "settings")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((path, name) in
            listOf(
                "" to "Rollouts",
                "plan" to "Plan",
                "publish" to "How to publish",
                "settings" to "Settings",
            )) if (path == tab) Action(name, isMain = true) {}
        else Action(name) { client.platform.path = "/apps/$id/$path".trimEnd('/') }
    }
    when (tab) {
        "plan" ->
            PlanEditor(
                app.plan,
                "For every rollout from now on. One that runs keeps the plan it began with.",
            ) {
                client.change(app.id, AppSettings(app.name, app.publicKey, it))
            }
        "publish" -> HowTo(client, app)
        "settings" -> Settings(client, app)
        else -> Overview(client, app)
    }
}

@Composable
private fun Overview(client: Client, app: App) {
    if (app.tracks.isNotEmpty()) Tracks(client, app)
    if (app.rollouts.isEmpty()) return HowTo(client, app)
    for (rollout in app.rollouts) Card(
        onClick = { client.platform.path = "/rollouts/${rollout.id}" }
    ) {
        Row {
            Box(Modifier.weight(1f)) { Standing(rollout) }
            Soft(ago(rollout.createdAt), small = true)
        }
        if (rollout.state.isActive) Track(rollout, rollout.progress(), Modifier.padding(top = 8.dp))
        if (rollout.devices > 0)
            Soft(
                "${count(rollout.devices, "device")} ran it, ${rollout.failed} went back",
                small = true,
            )
    }
}

@Composable
private fun Tracks(client: Client, app: App) = Card {
    val doing = rememberDoing()
    Heading("Tracks")
    Soft("Builds of branches. Only devices that choose one get it.")
    doing.failure?.let { Trouble(it) }
    for (track in app.tracks) Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                listOfNotNull(
                        track.pull?.let { "PR #$it" },
                        track.title.ifEmpty { track.branch },
                    )
                    .joinToString(" · ")
            )
            Soft(
                listOfNotNull(
                        track.commit.take(8).ifEmpty { null },
                        "changes that are not pushed".takeIf { track.changes },
                        track.machine,
                        ago(track.updatedAt),
                    )
                    .joinToString(", "),
                small = true,
            )
        }
        TextButton({
            client.platform.open("${client.platform.address}/${app.id}/track/${track.name}")
        }) {
            Text("Open", color = colors.ink)
        }
        TextButton({ doing { client.endTrack(app.id, track.name) } }) {
            Text("End", color = colors.redInk)
        }
    }
}

/** The three places where something has to be written, with the values of this app in them. */
@Composable
private fun HowTo(client: Client, app: App) {
    val address = "${client.platform.address}/${app.id}"
    Card {
        Heading("1. In the app")
        Soft(
            "Run overdub keygen for both keys, with --server $address so that a copy of them is safe here. The app asks for updates at its start, and once more after a new one has worked, so that you see it here."
        )
        Code(
            """
            // build.gradle.kts
            overdub {
                release = "1.4.0"
                publicKeys = listOf("${app.publicKey}", "…the one of the backup key…")
                server = "$address"
            }

            // at the start, such as Application.onCreate()
            OverdubApp.start(noBackupFilesDir.path)

            // at the beginning of the UI
            OverdubApp.UpdateEffect()
            """
                .trimIndent()
        )
    }
    Card {
        Heading("2. Publish")
        Soft("Publish the updates of this app together as one rollout.")
        Code(
            "export OVERDUB_TOKEN=…   # see Settings\noverdub update\noverdub publish --key overdub.key --server $address"
        )
    }
    val repository = app.repository?.takeIf { it.startsWith("github.com/") }?.substringAfter('/')
    if (repository != null)
        Card {
            Heading("Or in GitHub Actions")
            Soft("No token is needed: the server knows $repository by the identity of the job.")
            Code(
                """
                permissions: { contents: read, id-token: write }
                steps:
                  # …get the code, Java and the overdub command, then:
                  - run: overdub update
                  - run: |
                      printenv OVERDUB_KEY > overdub.key
                      overdub publish --key overdub.key --server $address
                    env: { OVERDUB_KEY: "${'$'}{{ secrets.OVERDUB_KEY }}" }
                """
                    .trimIndent()
            )
        }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Settings(client: Client, app: App) {
    val doing = rememberDoing()
    var name by remember(app.id) { mutableStateOf(app.name) }
    var key by remember(app.id) { mutableStateOf(app.publicKey) }
    var isRemoving by remember { mutableStateOf(false) }
    doing.failure?.let { Trouble(it) }
    Card {
        OutlinedTextField(
            name,
            { name = it },
            Modifier.fillMaxWidth(),
            label = { Text("Name") },
            singleLine = true,
        )
        OutlinedTextField(
            key,
            { key = it },
            Modifier.fillMaxWidth(),
            label = { Text("Public key") },
            singleLine = true,
            supportingText = {
                Text("Of the key that signs updates now. After a loss, that is your backup key.")
            },
        )
        Action(
            "Save",
            isMain = true,
            enabled = !doing.isBusy && (name != app.name || key != app.publicKey),
        ) {
            doing { client.change(app.id, AppSettings(name, key, app.plan)) }
        }
    }
    Keys(client, app)
    Messages(client, app)
    Tokens(client, app)
    Card {
        Heading("Builds in use")
        if (app.releases.isEmpty()) Soft("None has asked for an update yet.")
        for (release in app.releases) Row {
            Column(Modifier.weight(1f)) {
                Text(
                    listOfNotNull(release.name, release.target).joinToString(", ").ifEmpty {
                        "Unknown build"
                    }
                )
                Soft(release.build, small = true)
            }
            Soft(count(release.devices, "device"))
        }
        if (app.repository != null)
            Action("Read ${app.repository} again", enabled = !doing.isBusy) {
                doing { client.sync(app.id) }
            }
    }
    Card {
        Heading("Disconnect")
        Soft("Devices keep the update they have. All numbers are deleted.")
        Action("Disconnect ${app.name}") { isRemoving = true }
    }
    if (isRemoving)
        Ask(
            "Disconnect ${app.name}?",
            "Disconnect",
            {
                isRemoving = false
                doing {
                    client.remove(app.id)
                    client.platform.path = "/"
                }
            },
            { isRemoving = false },
        ) {
            Text(
                "Its ${count(app.rollouts.size, "rollout")} and all numbers are deleted. This cannot be undone. Only the encrypted keys stay here for 30 days."
            )
        }
}

/** What a computer or CI needs to publish. */
@Composable
private fun Tokens(client: Client, app: App) {
    val doing = rememberDoing()
    var token by remember { mutableStateOf<String?>(null) }
    var tokenName by remember { mutableStateOf("") }
    var isRevoking by remember { mutableStateOf(false) }
    Card {
        Heading("Tokens to publish")
        doing.failure?.let { Trouble(it) }
        Soft(
            "A token can only publish to this app, and every update for everybody still needs your key. A computer that builds branches gets one from `overdub track token`: it lets the server sign those, and Main is out of its reach."
        )
        for (t in app.tokens) Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (t.tracksOnly) "${t.name}, only tracks" else t.name)
                Soft(
                    "Made ${ago(t.createdAt)}, " +
                        (t.usedAt?.let { "used ${ago(it)}" } ?: "never used"),
                    small = true,
                )
            }
            TextButton({ doing { client.revoke(app.id, t.id) } }) {
                Text("Revoke", color = colors.redInk)
            }
        }
        if (app.tokens.isNotEmpty())
            Action("Revoke all tokens", enabled = !doing.isBusy) { isRevoking = true }
        OutlinedTextField(
            tokenName,
            { tokenName = it },
            Modifier.fillMaxWidth(),
            label = { Text("Name, such as the computer") },
            singleLine = true,
        )
        Action("New token", Glyph.PLUS, enabled = !doing.isBusy) {
            doing {
                val name = tokenName.ifBlank { "Token ${app.tokens.size + 1}" }
                token = client.token(app.id, name)
                tokenName = ""
            }
        }
    }
    token?.let {
        Ask("Your new token", "Done", { token = null }, { token = null }) {
            Soft("Copy it now. It is not shown again.")
            Code(it)
        }
    }
    if (isRevoking)
        Ask(
            "Revoke all tokens of ${app.name}?",
            "Revoke all",
            {
                isRevoking = false
                doing { client.revokeAll(app.id) }
            },
            { isRevoking = false },
        ) {
            Soft(
                "Every computer that publishes needs a new one, also for tracks. Those begin again with overdub track setup --replace."
            )
        }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Messages(client: Client, app: App) = Card {
    val doing = rememberDoing()
    var hook by remember(app.id) { mutableStateOf(app.hook) }
    var hasArrived by remember(app.id) { mutableStateOf(false) }
    Heading("Messages")
    Soft(
        "When a rollout pauses by itself or waits for approval, the server sends a message to this address. Slack, Mattermost and Matrix call it an incoming webhook. For Discord, add /slack to the address of the webhook."
    )
    OutlinedTextField(
        hook,
        {
            hook = it
            hasArrived = false
        },
        Modifier.fillMaxWidth(),
        label = { Text("Address for messages") },
        singleLine = true,
        supportingText = {
            Text("Whoever has it can write there. Only those who manage this app see it.")
        },
    )
    val isSaved = hook.trim() == app.hook
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Action("Save", isMain = true, enabled = !doing.isBusy && !isSaved) {
            doing {
                client.change(app.id, AppSettings(app.name, app.publicKey, app.plan, hook = hook))
            }
        }
        Action("Send a test message", enabled = !doing.isBusy && isSaved && app.hook.isNotEmpty()) {
            hasArrived = false
            doing {
                client.message(app.id)
                hasArrived = true
            }
        }
    }
    doing.failure?.let { Trouble(it) }
    if (hasArrived) Text("The test message has arrived.", color = colors.green)
}

/** A step as it is being written: half a number is no number. */
private class Draft(step: Step) {
    var percent by mutableStateOf(step.percent?.toString().orEmpty())
    var groups by mutableStateOf(step.groups.joinToString(" "))
    var hours by mutableStateOf(step.hours.toString())
    var approval by mutableStateOf(step.approval)

    /** Null if one of the numbers is none. */
    fun step(): Step? {
        val share =
            percent.trim().takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: return null }
        return Step(share, words(groups), hours.trim().toIntOrNull() ?: return null, approval)
    }
}

private fun words(text: String) = text.split(' ', ',').filter { it.isNotBlank() }

@Composable
private fun PlanEditor(plan: Plan, note: String, save: suspend (Plan) -> Unit) {
    val doing = rememberDoing()
    var saved by remember { mutableStateOf(plan) }
    val steps = remember { mutableStateListOf<Draft>().apply { addAll(plan.steps.map(::Draft)) } }
    var failed by remember { mutableStateOf(plan.stop.failed.shown()) }
    var devices by remember { mutableStateOf(plan.stop.devices.toString()) }
    var signals by remember {
        mutableStateOf(
            plan.stop.signals.entries.joinToString(", ") { "${it.key} ${it.value.shown()}" }
        )
    }

    val limits =
        signals
            .split(',')
            .filter { it.isNotBlank() }
            .map { it.trim().split(' ').filter(String::isNotEmpty) }
    val draft =
        steps
            .map { it.step() }
            .takeIf { null !in it }
            ?.filterNotNull()
            ?.let { list ->
                val stop =
                    Stop(
                        failed.trim().toDoubleOrNull() ?: return@let null,
                        devices.trim().toIntOrNull() ?: return@let null,
                        limits.associate {
                            (it.getOrNull(1)?.toDoubleOrNull() ?: return@let null).let { limit ->
                                it[0] to limit
                            }
                        },
                    )
                Plan(list, stop)
            }
    val problem = if (draft == null) "Something in it is not a number." else draft.problem()

    Soft(note)
    for ((i, step) in steps.withIndex()) Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Step ${i + 1}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (steps.size > 1)
                TextButton({ steps.remove(step) }) { Text("Remove", color = colors.soft) }
        }
        StepFields(step, isLast = i == steps.lastIndex)
    }
    Action("Add a step", Glyph.PLUS) {
        val before = steps.getOrNull(steps.size - 2)?.percent?.toIntOrNull() ?: 0
        steps.add(
            steps.lastIndex.coerceAtLeast(0),
            Draft(Step(percent = (before + Plan.EVERYBODY) / 2)),
        )
    }
    Card {
        Heading("Pause by itself")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Field("Devices that went back, %", failed, 220.dp) { failed = it }
            Field("Devices before the next step", devices, 240.dp) { devices = it }
        }
        OutlinedTextField(
            signals,
            { signals = it },
            Modifier.fillMaxWidth(),
            label = { Text("Signals of your app") },
            singleLine = true,
            supportingText = {
                Text(
                    "Such as “checkout-failed 1.5, checkout-done 0.8”: at most 1.5 times as often as without the update, at least 0.8 times."
                )
            },
        )
        Soft(
            "At least three devices have to go back. Only people take an update back: anybody could tell the server that their device has crashed.",
            small = true,
        )
    }
    HorizontalDivider(color = colors.line)
    doing.failure?.let { Trouble(it) }
    if (problem != null) Trouble(problem) else draft?.let { Text(it.sentence()) }
    Action(
        if (draft == saved) "Saved" else "Save the plan",
        isMain = true,
        enabled = problem == null && !doing.isBusy && draft != saved,
    ) {
        doing {
            draft?.let {
                save(it)
                saved = it
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepFields(step: Draft, isLast: Boolean) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Field("Share of all, %", step.percent, 150.dp) { step.percent = it }
        Field("Groups first, such as staff", step.groups, 240.dp) { step.groups = it }
        Field(if (isLast) "Watch for, hours" else "Hours before the next", step.hours, 200.dp) {
            step.hours = it
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(step.approval, { step.approval = it })
        Text("Begins only when somebody approves it")
    }
}

@Composable
private fun Field(label: String, value: String, width: Dp, change: (String) -> Unit) =
    OutlinedTextField(
        value,
        change,
        Modifier.widthIn(max = width).width(width),
        label = { Text(label) },
        singleLine = true,
    )
