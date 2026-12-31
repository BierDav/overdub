package at.quickme.overdub.console

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val REFRESH = 5.seconds

@Composable
fun Console(platform: Platform, font: FontFamily) =
    Look(font) {
        CompositionLocalProvider(LocalCopy provides platform::copy) {
            val client = remember { Client(platform) }
            val session by read(client, Unit) { session() }
            val now = session
            when {
                now == null -> Waiting()
                now.value == null -> Page { Trouble(now.failure.orEmpty()) }
                now.value.name == null ->
                    if (platform.session == null) SignIn(client, now.value)
                    else LaunchedEffect(Unit) { platform.signedOut() }
                else ->
                    Column(Modifier.fillMaxSize()) {
                        Bar(client, now.value)
                        Screen(client)
                    }
            }
        }
    }

@Composable
private fun Screen(client: Client) {
    val parts = client.platform.path.trim('/').split('/')
    when {
        parts[0] == "apps" && parts.size > 1 ->
            AppScreen(client, parts[1], parts.getOrNull(2).orEmpty())
        parts[0] == "rollouts" && parts.size > 1 -> RolloutScreen(client, parts[1])
        parts[0] == "connect" -> Page { Connect(client, isFirst = false) }
        else -> Home(client)
    }
}

/** What was read last, and what went wrong since. */
class Read<T>(val value: T?, val failure: String?)

/**
 * Reads again every few seconds, and at once after a change. The last value stays when it fails.
 */
@Composable
fun <T> read(client: Client, key: Any, action: suspend Client.() -> T) =
    remember(key) { mutableStateOf<Read<T>?>(null) }
        .also { state ->
            LaunchedEffect(key, client.changes) {
                while (true) {
                    state.value =
                        try {
                            Read(client.action(), null)
                        } catch (e: Failed) {
                            Read(state.value?.value, e.message)
                        }
                    delay(REFRESH)
                }
            }
        }

/**
 * Does something on the server. [failure] says what went wrong, [isBusy] keeps from doing it twice.
 */
class Doing(private val run: (suspend () -> Unit) -> Unit) {
    var isBusy by mutableStateOf(false)
    var failure by mutableStateOf<String?>(null)

    operator fun invoke(action: suspend () -> Unit) {
        if (!isBusy) run(action)
    }
}

@Composable
fun rememberDoing(): Doing {
    val scope = rememberCoroutineScope()
    return remember {
        lateinit var doing: Doing
        doing = Doing { action ->
            doing.isBusy = true
            doing.failure = null
            scope.launch {
                try {
                    action()
                } catch (e: Failed) {
                    doing.failure = e.message
                } finally {
                    doing.isBusy = false
                }
            }
        }
        doing
    }
}

@Composable
fun Page(content: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 920.dp)
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 28.dp),
            Arrangement.spacedBy(20.dp),
            content = content,
        )
    }

@Composable
fun Title(text: String) =
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge)

@Composable
fun Waiting() =
    Box(Modifier.fillMaxWidth().padding(60.dp), Alignment.Center) {
        CircularProgressIndicator(color = colors.red)
    }

@Composable
private fun Bar(client: Client, session: Session) {
    var isOpen by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf<String?>(null) }
    val doing = rememberDoing()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterVertically,
    ) {
        Row(
            Modifier.clickable { client.platform.path = "/" }.padding(4.dp),
            Arrangement.spacedBy(10.dp),
            Alignment.CenterVertically,
        ) {
            Mark()
            Text("Overdub", style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.weight(1f))
        Box {
            TextButton({ isOpen = true }) { Text(session.name.orEmpty(), color = colors.ink) }
            DropdownMenu(isOpen, { isOpen = false }) {
                for (account in session.accounts) Soft(
                    account,
                    Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                    small = true,
                )
                if (client.platform.session == null)
                    DropdownMenuItem(
                        { Text("Use the desktop app") },
                        {
                            isOpen = false
                            doing { code = client.code() }
                        },
                    )
                DropdownMenuItem(
                    { Text("Sign out") },
                    {
                        isOpen = false
                        doing { client.signOut() }
                    },
                )
            }
        }
    }
    code?.let {
        Ask("Sign in to the desktop app", "Done", { code = null }, { code = null }) {
            Soft(
                "Start it with this server, and paste the code when it asks. Whoever has the code is signed in as you for seven days."
            )
            Code(client.platform.address)
            Code(it)
        }
    }
}

@Composable
private fun SignIn(client: Client, session: Session) {
    val doing = rememberDoing()
    var token by remember { mutableStateOf("") }
    var isAdmin by remember { mutableStateOf(session.provider == null) }
    val problem =
        client.platform.path.takeIf { it.startsWith("/problem/") }?.removePrefix("/problem/")
    Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 420.dp), Arrangement.spacedBy(20.dp)) {
            Mark()
            Title("See your updates arrive")
            Soft(
                "Send an update to a few devices first, watch how it does, and go on when you are sure."
            )
            problem?.let { Trouble(it) }
            doing.failure?.let { Trouble(it) }
            if (session.provider != null) {
                Action("Sign in with ${session.provider}", isMain = true) {
                    client.platform.open("/api/auth/login")
                }
                Soft("Your repositories on GitHub and Gitea come along.", small = true)
            }
            if (!isAdmin)
                TextButton({ isAdmin = true }, contentPadding = PaddingValues(0.dp)) {
                    Text(
                        "Sign in with the admin token",
                        color = colors.soft,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            else {
                val go = { doing { client.signIn(token.trim()) } }
                OutlinedTextField(
                    token,
                    { token = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Admin token") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardActions = KeyboardActions { go() },
                )
                Action(
                    "Sign in",
                    isMain = session.provider == null,
                    enabled = token.isNotBlank() && !doing.isBusy,
                    onClick = go,
                )
            }
        }
    }
}

@Composable
private fun Home(client: Client) = Page {
    val apps by read(client, "apps") { apps() }
    val now = apps
    now?.failure?.let { Trouble(it) }
    val list = now?.value
    when {
        now == null -> Waiting()
        list == null -> Unit
        list.isEmpty() -> {
            RemovedKeyCopies(client)
            Connect(client, isFirst = true)
        }
        else -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Title("Your apps") }
                Action("Connect an app", Glyph.PLUS) { client.platform.path = "/connect" }
            }
            // what needs somebody comes first, then what moves
            val order = listOf(State.PAUSED, State.WAITING, State.RUNNING)
            for (app in
                list.sortedBy { a ->
                    order.indexOf(a.rollouts.firstOrNull()?.state).let {
                        if (it < 0) order.size else it
                    }
                }) Card(onClick = { client.platform.path = "/apps/${app.id}" }) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(app.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    Soft(count(app.devices, "device"), small = true)
                }
                val rollout = app.rollouts.firstOrNull()
                if (rollout == null) Soft("No rollout yet. Open it to see how to publish one.")
                else {
                    Standing(rollout)
                    if (rollout.state.isActive)
                        Track(rollout, rollout.progress(), Modifier.padding(top = 8.dp))
                }
            }
            RemovedKeyCopies(client)
        }
    }
}

/** The title of a rollout, and how it does. */
@Composable
fun Standing(rollout: Rollout) =
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.padding(top = 7.dp)) { Dot(stateColor(rollout.state)) }
        Column {
            Text(rollout.title, style = MaterialTheme.typography.titleMedium)
            Text(
                rollout.sentence(),
                color =
                    if (rollout.state == State.PAUSED || rollout.state == State.WAITING)
                        colors.redInk
                    else colors.soft,
            )
        }
    }

/** Shows the repositories that came with the sign-in. Those with Overdub in them come first. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Connect(client: Client, isFirst: Boolean) {
    val doing = rememberDoing()
    var found by remember { mutableStateOf<Repositories?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var chosen by remember { mutableStateOf<Repository?>(null) }
    var isOther by remember { mutableStateOf(false) }
    var words by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            found = client.repositories()
        } catch (e: Failed) {
            failure = e.message
        }
    }
    Title(if (isFirst) "Connect your first app" else "Connect an app")
    val repositories = found
    when {
        failure != null -> Trouble(failure.orEmpty())
        repositories == null -> Waiting()
        chosen != null || isOther || repositories.list.isEmpty() -> {
            repositories.problems.forEach { Trouble(it) }
            NewApp(
                client,
                chosen,
                doing,
                if (repositories.list.isEmpty()) null
                else
                    ({
                        chosen = null
                        isOther = false
                    }),
            )
        }
        else -> {
            Soft(
                "Whoever can push to a repository can also manage its rollouts here. Nobody has to be invited."
            )
            repositories.problems.forEach { Trouble(it) }
            if (repositories.list.size > MANY)
                OutlinedTextField(
                    words,
                    { words = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Find a repository") },
                    singleLine = true,
                )
            val shown = repositories.list.filter { words.trim().lowercase() in it.id.lowercase() }
            val (ready, others) = shown.partition { it.releases.isNotEmpty() }
            if (ready.isNotEmpty()) {
                Heading("With Overdub")
                ready.forEach { RepositoryRow(it, client) { chosen = it } }
            }
            if (others.isNotEmpty()) {
                Heading(if (ready.isEmpty()) "Your repositories" else "Others")
                others.take(MANY * 2).forEach { RepositoryRow(it, client) { chosen = it } }
            }
            if (shown.isEmpty()) Soft("No repository has “$words” in its name.")
            TextButton({ isOther = true }) {
                Text("Connect an app without a repository", color = colors.ink)
            }
        }
    }
}

@Composable
private fun RepositoryRow(repository: Repository, client: Client, choose: () -> Unit) =
    Card(
        onClick = {
            if (repository.app != null) client.platform.path = "/apps/${repository.app}"
            else choose()
        }
    ) {
        Text(repository.name, style = MaterialTheme.typography.titleMedium)
        Soft(
            when {
                repository.app != null -> "Connected. Open it."
                repository.releases.isEmpty() ->
                    repository.id.substringBefore('/') + ", no release with Overdub yet"
                else ->
                    repository.id.substringBefore('/') +
                        ", with " +
                        count(repository.releases.size, "release") +
                        ": " +
                        repository.releases.takeLast(RECENT).joinToString()
            },
            small = true,
        )
    }

@Composable
private fun NewApp(client: Client, repository: Repository?, doing: Doing, back: (() -> Unit)?) =
    Card {
        var name by remember {
            mutableStateOf(
                repository?.name?.substringAfter('/')?.replaceFirstChar(Char::uppercase).orEmpty()
            )
        }
        var key by remember { mutableStateOf("") }
        if (repository != null) Soft(repository.id)
        OutlinedTextField(
            name,
            { name = it },
            Modifier.fillMaxWidth(),
            label = { Text("Name of the app") },
            singleLine = true,
        )
        OutlinedTextField(
            key,
            { key = it },
            Modifier.fillMaxWidth(),
            label = { Text("Public key") },
            singleLine = true,
            supportingText = {
                Text(
                    "The first of publicKeys in your build file. If you have no key yet, leave this empty and run `overdub keygen --server …` with the address that you see next. The private key never comes here in a form that this server could read."
                )
            },
        )
        doing.failure?.let { Trouble(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Action(
                "Connect",
                isMain = true,
                enabled = name.isNotBlank() && !doing.isBusy,
            ) {
                doing {
                    val app = client.connect(AppSettings(name, key, repository = repository?.id))
                    client.platform.path = "/apps/${app.id}"
                }
            }
            if (back != null) Action("Back", onClick = back)
        }
    }

private const val MANY = 12
private const val RECENT = 4
