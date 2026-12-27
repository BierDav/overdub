package at.quickme.overdub.android

import androidx.activity.compose.LocalActivity
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

/** Keep this outside the part of the UI that a live preview can replace. */
@Composable
fun rememberApkUpdates(
    safeToInstall: Boolean = true,
    groups: Set<String> = emptySet(),
): ApkUpdates {
    val context = LocalContext.current
    val updates = remember(context) { ApkUpdates.get(context) }
    LifecycleResumeEffect(updates, safeToInstall, groups) {
        updates.foreground(safeToInstall, groups)
        onPauseOrDispose { updates.background() }
    }
    return updates
}

@Composable
fun OverdubUpdateDialog(updates: ApkUpdates) {
    val activity = LocalActivity.current ?: return
    val state by updates.state.collectAsState()
    when (val shown = state) {
        is ApkUpdateState.Available -> {
            val r = shown.release
            Prompt(
                "Development build ${r.versionName}",
                "${r.versionCode} · ${(r.size+1048575)/1048576} MiB\n${r.notes}\nUpdating closes the app.",
                "Download and install",
                updates::download,
                updates::dismiss,
            )
        }
        ApkUpdateState.AwaitingShizuku ->
            AlertDialog(
                onDismissRequest = updates::dismiss,
                title = { Text("Use Shizuku for updates?") },
                text = {
                    Text(
                        "Shizuku gives this entire development app, including live preview code, elevated access. Only authorize it if you trust every preview source. Future updates can install without asking."
                    )
                },
                confirmButton = {
                    TextButton(onClick = updates::authorizeShizuku) { Text("Authorize") }
                },
                dismissButton = {
                    TextButton(onClick = updates::useAndroidInstaller) {
                        Text("Use Android installer")
                    }
                },
            )
        ApkUpdateState.AwaitingApproval ->
            Prompt(
                "Confirm installation",
                "Android needs your approval to install this development build.",
                "Continue",
                { updates.approve(activity) },
                updates::dismiss,
            )
        is ApkUpdateState.Failed ->
            Prompt(
                "Could not update",
                shown.message,
                "Retry",
                { updates.checkForUpdates(manual = true) },
                updates::dismiss,
            )
        is ApkUpdateState.Downloading -> LinearProgressIndicator(progress = { shown.progress })
        ApkUpdateState.Installing,
        ApkUpdateState.Verifying -> LinearProgressIndicator()
        else -> Unit
    }
}

@Composable
private fun Prompt(
    title: String,
    message: String,
    action: String,
    accept: () -> Unit,
    dismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = accept) { Text(action) } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Later") } },
    )
}
