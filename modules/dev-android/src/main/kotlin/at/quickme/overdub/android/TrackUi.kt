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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.overdub.apk.TrackInfo

internal const val ONE_WAY =
    "It changes the database. You can only return to Main when Main has this change as well, or without your data."

/** Null if the app is not set up for tracks. */
@Composable
fun rememberTracks(): Tracks? {
    val context = LocalContext.current
    return remember(context) { Tracks.get(context) }
}

/** What people should know before they open a build. */
val TrackInfo.details: String
    get() =
        listOfNotNull(
                title.takeIf { it.isNotEmpty() && it != label && it != name },
                "Branch $name".takeIf { !isMain && name != label },
                "Commit ${commit.take(8)}".takeIf { commit.isNotEmpty() },
                "with changes that are not pushed".takeIf { changes },
                "from $machine".takeIf { machine.isNotEmpty() },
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
        TrackStep.Looking -> Question("One moment…", "", null, step, tracks)
        is TrackStep.Open ->
            Question(
                "Switch to ${step.track.label}?",
                listOfNotNull(
                        step.track.details.ifEmpty { null },
                        if (step.size > 0)
                            "${megabytes(step.size)} MB. The app closes, open it again."
                        else "The app starts again.",
                        "It runs with your account and your data.".takeIf { !step.track.isMain },
                        ONE_WAY.takeIf { step.isOneWay },
                    )
                    .joinToString("\n\n"),
                "Switch",
                step,
                tracks,
            )
        is TrackStep.Blocked ->
            Question(
                "${step.track.label} does not know your data",
                listOfNotNull(
                        step.track.details.ifEmpty { null },
                        "A build on this phone has changed the database, and ${step.track.label} cannot read it yet. Wait for a build that can, or delete everything in this app and sign in again.",
                    )
                    .joinToString("\n\n"),
                "Delete everything",
                step,
                tracks,
            )
        is TrackStep.Preview ->
            if (step.isKnown)
                Question(
                    "Show ${step.link.name}?",
                    "This is the code on your computer ${step.link.fingerprint}. It runs with your account and your data, until you close the app.",
                    "Show",
                    step,
                    tracks,
                )
            else
                Question(
                    "Trust a new computer?",
                    "Whoever controls it can run any code in this app, read your data and use your account. Only continue if `overdub dev` shows the same code on a computer of yours:\n\n${step.link.fingerprint}",
                    "Trust it",
                    step,
                    tracks,
                )
        is TrackStep.Failed -> Question("That did not work", step.message, null, step, tracks)
    }
}

/** Says that the app is not Main, and where the way back is. Shows nothing on Main. */
@Composable
fun OverdubTrackBar(tracks: Tracks, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val state by tracks.state.collectAsState()
    val track = state.current
    if (track.isMain && state.preview == null) return
    Surface(
        modifier.fillMaxWidth().clickable(onClick = onClick),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            when {
                state.preview != null -> "Live preview of ${state.preview?.name}"
                state.hasEnded -> "${track.label} has ended"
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
            TextButton(onClick = tracks::stopPreview) { Text("Stop the live preview") }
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
            "Live preview of ${preview.name}",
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
            TextButton(onClick = tracks::cancel) { Text(if (yes == null) "Close" else "Cancel") }
        },
    )
