package at.quickme.overdub.console

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** What is missing, null if nothing is as far as the server can know. */
private fun App.missingKey(): String? =
    when {
        keys.isEmpty() -> "No copy of the key is stored here."
        publicKey.isNotEmpty() && keys.none { publicKey in it.publicKeys } ->
            "No copy here says that it has the current key."
        else -> null
    }

/** On every page of the app: later it is too late. */
@Composable
fun KeyWarning(client: Client, app: App, isInSettings: Boolean) {
    val missing = app.missingKey() ?: return
    Trouble("$missing Without it, a lost computer can end all updates of the installed apps.") {
        if (!isInSettings)
            Action("Keep the key") { client.platform.path = "/apps/${app.id}/settings" }
    }
}

/** The encrypted keys. Nothing here ever asks for a code: a server could read it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Keys(client: Client, app: App) = Card {
    val doing = rememberDoing()
    var isAdding by remember { mutableStateOf(false) }
    var file by remember { mutableStateOf("") }
    val address = "${client.platform.address}/${app.id}"
    Heading("Copies of the signing keys")
    Soft(
        "If you lose your computer and the recovery codes, nobody can ever update the installed apps again. This server keeps the keys encrypted and cannot open them. Only the overdub command asks for a code. Never type one here or on another page."
    )
    doing.failure?.let { Trouble(it) }
    for (copy in app.keys) Copy(copy, app)
    if (app.keys.isEmpty())
        Code(
            if (app.publicKey.isEmpty()) "overdub keygen --server $address"
            else "overdub key save overdub.key overdub.backup.key --server $address"
        )
    else {
        Soft("Whether a code still opens a copy, only this can tell:")
        Code("overdub key check --server $address")
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (app.keys.isNotEmpty()) Download(client, "/apps/${app.id}/keys")
        Action(if (isAdding) "Cancel" else "Add overdub.keys by hand") { isAdding = !isAdding }
    }
    if (isAdding) {
        OutlinedTextField(
            file,
            { file = it },
            Modifier.fillMaxWidth(),
            label = { Text("What is in overdub.keys") },
            maxLines = 8,
        )
        Action("Add", isMain = true, enabled = file.isNotBlank() && !doing.isBusy) {
            doing {
                client.addKeys(app.id, file)
                file = ""
                isAdding = false
            }
        }
    }
}

@Composable
private fun Copy(copy: KeyCopy, app: App) {
    Text("Stored ${ago(copy.createdAt)} by ${copy.who}")
    val keys = count(copy.publicKeys.size, "key")
    Soft(
        when (app.publicKey) {
            "" -> "Says that it has $keys."
            in copy.publicKeys -> "Says that it has $keys, also the current one."
            else -> "Says that it has $keys, but not the current one."
        },
        small = true,
    )
}

@Composable
private fun Download(client: Client, path: String) {
    val doing = rememberDoing()
    val copy = LocalCopy.current
    // the desktop app is signed in by itself, and the browser may not be
    if (client.platform.session == null)
        Action("Download overdub.keys") {
            client.platform.open("${client.platform.address}/api$path")
        }
    else Action("Copy overdub.keys") { doing { copy(client.keys(path)) } }
    doing.failure?.let { Trouble(it) }
}

/** Of apps that somebody has disconnected, maybe by mistake or to do harm. */
@Composable
fun RemovedKeyCopies(client: Client) {
    val removed by read(client, "removed-keys") { removedKeys() }
    removed?.failure?.let { Trouble(it) }
    for (app in removed?.value.orEmpty()) Card {
        Heading("Keys of ${app.app}, which was disconnected")
        Soft(
            "${app.removedBy.ifEmpty { "Somebody" }} disconnected it ${ago(app.removedAt)}. Its encrypted keys stay here for 30 days after that. If the app is still in use, keep them now, connect it again and add them there."
        )
        Download(client, "/removed-keys/${app.id}")
    }
}
