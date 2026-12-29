package at.quickme.overdub.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.overdub.apk.TrackInfo

/** Null if the app is not set up for tracks. */
@Composable
fun rememberTracks(): Tracks? {
    val context = LocalContext.current
    return remember(context) { Tracks.get(context) }
}

/** What people should know before they open a build. */
val TrackInfo.details: String
    @Composable
    get() =
        listOfNotNull(
                title.takeIf { it.isNotEmpty() && it != label && it != name },
                stringResource(R.string.overdub_branch, name).takeIf { !isMain && name != label },
                stringResource(R.string.overdub_commit, commit.take(8)).takeIf {
                    commit.isNotEmpty()
                },
                stringResource(R.string.overdub_changes).takeIf { changes },
                stringResource(R.string.overdub_machine, machine).takeIf { machine.isNotEmpty() },
            )
            .joinToString(", ")

/**
 * Asks before the app switches, also after a link. Put it next to [OverdubUpdateDialog], outside of
 * what a preview can replace.
 */
@Composable
fun OverdubTrackDialog(tracks: Tracks) {
    val state by tracks.state.collectAsState()
    when (val step = state.step) {
        TrackStep.None -> Unit
        TrackStep.Looking -> Question(stringResource(R.string.overdub_wait), "", null, step, tracks)
        is TrackStep.Open ->
            Question(
                stringResource(R.string.overdub_open_title, step.track.label),
                listOfNotNull(
                        step.track.details.ifEmpty { null },
                        if (step.size > 0)
                            stringResource(R.string.overdub_open_download, megabytes(step.size))
                        else stringResource(R.string.overdub_open_restart),
                        stringResource(R.string.overdub_open_data).takeIf { !step.track.isMain },
                        stringResource(R.string.overdub_one_way).takeIf { step.isOneWay },
                    )
                    .joinToString("\n\n"),
                stringResource(R.string.overdub_open),
                step,
                tracks,
            )
        is TrackStep.Blocked ->
            Question(
                stringResource(R.string.overdub_blocked_title, step.track.label),
                listOfNotNull(
                        step.track.details.ifEmpty { null },
                        stringResource(R.string.overdub_blocked_text, step.track.label),
                    )
                    .joinToString("\n\n"),
                stringResource(R.string.overdub_delete),
                step,
                tracks,
            )
        is TrackStep.Preview ->
            if (step.isKnown)
                Question(
                    stringResource(R.string.overdub_preview_title, step.link.name),
                    stringResource(R.string.overdub_preview_text, step.link.fingerprint),
                    stringResource(R.string.overdub_preview),
                    step,
                    tracks,
                )
            else
                Question(
                    stringResource(R.string.overdub_trust_title),
                    stringResource(R.string.overdub_trust_text, step.link.fingerprint),
                    stringResource(R.string.overdub_trust),
                    step,
                    tracks,
                )
        is TrackStep.Failed ->
            Question(stringResource(R.string.overdub_failed), step.message, null, step, tracks)
    }
}

/** Says that the app is not Main, and where the way back is. Shows nothing on Main. */
@Composable
fun OverdubTrackBar(tracks: Tracks, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val state by tracks.state.collectAsState()
    val track = state.current
    val preview = state.preview
    if (track.isMain && preview == null) return
    Surface(
        modifier.fillMaxWidth().clickable(onClick = onClick),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            when {
                preview != null -> stringResource(R.string.overdub_live, preview.name)
                state.hasEnded -> stringResource(R.string.overdub_ended, track.label)
                else -> "${track.label} ${track.title.takeIf { it != track.label }.orEmpty()}"
            },
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** All tracks of the server, and the last live previews. A click asks with [OverdubTrackDialog]. */
@Composable
fun OverdubTrackList(tracks: Tracks, modifier: Modifier = Modifier) {
    val state by tracks.state.collectAsState()
    LaunchedEffect(tracks) { tracks.refresh() }
    Column(modifier) {
        if (state.preview != null)
            TextButton(onClick = tracks::stopPreview) {
                Text(stringResource(R.string.overdub_stop))
            }
        for (track in state.all) Column(
            Modifier.fillMaxWidth()
                .clickable(enabled = track.name != state.current.name) { tracks.open(track.name) }
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            val mark = if (track.name == state.current.name) " ✓" else ""
            Text(track.label + mark, style = MaterialTheme.typography.titleMedium)
            if (track.details.isNotEmpty())
                Text(track.details, style = MaterialTheme.typography.bodyMedium)
        }
        for (preview in state.previews) Text(
            stringResource(R.string.overdub_live, preview.name),
            Modifier.fillMaxWidth()
                .clickable(enabled = preview.key != state.devServer) { tracks.preview(preview) }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

private fun megabytes(size: Long) = (size + 1_048_575) / 1_048_576

@Composable
private fun Question(title: String, text: String, yes: String?, step: TrackStep, tracks: Tracks) =
    AlertDialog(
        onDismissRequest = tracks::cancel,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            if (yes != null) TextButton(onClick = { tracks.confirm(step) }) { Text(yes) }
        },
        dismissButton = {
            TextButton(onClick = tracks::cancel) {
                Text(
                    stringResource(
                        if (yes == null) R.string.overdub_close else R.string.overdub_cancel
                    )
                )
            }
        },
    )
