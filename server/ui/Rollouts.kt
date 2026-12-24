package at.quickme.overdub.console

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable
fun Ask(
    title: String,
    yes: String,
    onYes: () -> Unit,
    onNo: () -> Unit,
    content: @Composable () -> Unit,
) =
    AlertDialog(
        onDismissRequest = onNo,
        confirmButton = { Action(yes, isMain = true, onClick = onYes) },
        dismissButton = {
            if (onYes != onNo) TextButton(onNo) { Text("Cancel", color = colors.ink) }
        },
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } },
        containerColor = colors.paper,
    )

@Composable
fun RolloutScreen(client: Client, id: String) = Page {
    val state by read(client, id) { rollout(id) }
    state?.failure?.let { Trouble(it) }
    val rollout = state?.value
    if (state == null) Waiting()
    if (rollout == null) return@Page
    TextButton({ client.platform.path = "/apps/${rollout.app}" }) {
        Text("All rollouts of this app", color = colors.soft)
    }
    Title(rollout.title)
    Soft("Published by ${rollout.createdBy}, ${ago(rollout.createdAt)}")
    Card {
        Text(
            rollout.sentence(),
            style = MaterialTheme.typography.bodyLarge,
            color =
                if (rollout.state == State.PAUSED || rollout.state == State.WAITING) colors.redInk
                else colors.ink,
        )
        Track(rollout, rollout.progress(), Modifier.padding(vertical = 10.dp))
        Transport(client, rollout)
    }
    rollout.undelivered?.let {
        Trouble("The last message about this rollout has not arrived. $it") {
            Action("Settings") { client.platform.path = "/apps/${rollout.app}/settings" }
        }
    }
    Figures(rollout)
    if (rollout.history.size > 1) Card { Curve(rollout.history) }
    Crashes(rollout)
    Signals(rollout)
    Builds(rollout)
    Card {
        Heading("What happened")
        for (event in rollout.events) Row {
            Text(
                event.what(),
                Modifier.weight(1f),
            )
            Soft(ago(event.at), small = true)
        }
    }
}

private fun Event.what() =
    (if (who == null) text else "$who: $text").replaceFirstChar(Char::uppercase)

/** The buttons of a recorder. Only those that do something now are there. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Transport(client: Client, rollout: Rollout) {
    val doing = rememberDoing()
    var isAsking by remember { mutableStateOf<String?>(null) }
    val next = rollout.plan.steps.getOrNull(rollout.step + 1)
    // a question stays the same while the numbers behind it go on
    var asked by remember { mutableStateOf(rollout) }
    fun ask(action: String) {
        asked = rollout
        isAsking = action
    }
    fun act(action: String, seen: Rollout = rollout) = doing { client.act(seen, action) }
    doing.failure?.let { Trouble(it) }
    if (!rollout.state.isActive && rollout.undo == null) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (rollout.state) {
            State.RUNNING -> {
                Action("Pause", Glyph.PAUSE, isMain = true, enabled = !doing.isBusy) {
                    act("pause")
                }
                Action(
                    if (next == null) "Finish now" else "Go to ${next.shown()} now",
                    Glyph.NEXT,
                    enabled = !doing.isBusy,
                ) {
                    ask("continue")
                }
            }
            State.WAITING -> {
                Action(
                    "Approve ${next?.shown().orEmpty()}",
                    Glyph.PLAY,
                    isMain = true,
                    enabled = !doing.isBusy,
                ) {
                    act("continue")
                }
                Action("Pause", Glyph.PAUSE, enabled = !doing.isBusy) { act("pause") }
            }
            State.PAUSED ->
                Action("Resume", Glyph.PLAY, isMain = true, enabled = !doing.isBusy) {
                    act("resume")
                }
            else -> Unit
        }
        if (rollout.undo != null)
            Action("Take back", Glyph.UNDO, enabled = !doing.isBusy) { ask("undo") }
    }
    val then = asked.plan.steps.getOrNull(asked.step + 1)
    when (isAsking) {
        "undo" ->
            Ask(
                "Take “${asked.title}” back?",
                "Take back",
                {
                    isAsking = null
                    act("undo", asked)
                },
                { isAsking = null },
            ) {
                Text(
                    "${count(asked.devices, "device")} went to this version. At the next start after they have asked the server, they return to " +
                        (asked.undo?.ifEmpty { null }
                            ?: "the app as it was shipped, also without earlier updates") +
                        "."
                )
                Text(
                    "This rollout cannot go on afterwards. Publish the update again when it is repaired."
                )
            }
        "continue" ->
            Ask(
                if (then == null) "Finish now?" else "Go to ${then.shown()} now?",
                "Go on",
                {
                    isAsking = null
                    act("continue", asked)
                },
                { isAsking = null },
            ) {
                Text(
                    "So far, ${count(asked.devices, "device")} ran it and ${asked.failed} went back."
                )
                if (asked.devices < asked.plan.stop.devices)
                    Text(
                        "Your plan wants ${asked.plan.stop.devices} devices before the next step.",
                        color = colors.redInk,
                    )
            }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Figures(rollout: Rollout) = Card {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(44.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Figure("${rollout.devices}", "of ${rollout.eligible} devices ran it")
        Figure("${rollout.worked}", "say that it works")
        val isBad = rollout.failed >= 3 && rollout.failedPercent > rollout.plan.stop.failed
        Figure(
            "${rollout.failed}",
            if (rollout.failed == 0) "went back"
            else
                "went back, ${rollout.failedPercent.shown()} %. Limit ${rollout.plan.stop.failed.shown()} %",
            if (isBad) colors.redInk else colors.ink,
        )
    }
}

@Composable
private fun Figure(value: String, text: String, color: Color = colors.ink) =
    Column(Modifier.widthIn(min = 120.dp)) {
        Text(value, color = color, style = MaterialTheme.typography.headlineSmall)
        Soft(text, small = true)
    }

@Composable
private fun Crashes(rollout: Rollout) {
    if (rollout.crashes.isEmpty()) return
    Card {
        Heading("Where it crashed")
        Soft(
            "Functions of the update stand after “in”. Messages are left out, because they often contain what somebody has typed.",
            small = true,
        )
        for (crash in rollout.crashes) {
            var isOpen by remember(crash.trace) { mutableStateOf(rollout.crashes.size == 1) }
            HorizontalDivider(color = colors.line)
            Row(Modifier.fillMaxWidth().clickable { isOpen = !isOpen }.padding(vertical = 4.dp)) {
                Column(Modifier.weight(1f)) {
                    val lines = crash.trace.lines()
                    Text(
                        lines.first().substringAfterLast('.'),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    lines.drop(1).firstOrNull()?.let { Soft(it.trim(), small = true) }
                }
                Soft("${count(crash.devices, "device")}, ${ago(crash.lastAt)}", small = true)
            }
            if (isOpen) Code(crash.trace)
        }
    }
}

@Composable
private fun Signals(rollout: Rollout) {
    if (rollout.signals.isEmpty()) return
    Card {
        Heading("Does the app do its job?")
        Soft(
            "How often a signal came each time that an app checked in, with the update and without it.",
            small = true,
        )
        for (signal in rollout.signals) Row {
            Column(Modifier.weight(1f)) {
                Text(signal.name)
                signal.limit?.let {
                    Soft(
                        if (it >= 1) "Pauses above ${it.shown()} times"
                        else "Pauses below ${it.shown()} times",
                        small = true,
                    )
                }
            }
            Text(rates(signal.with, signal.without))
        }
    }
}

private fun rates(with: Double?, without: Double?): String =
    if (with == null || without == null) "Not measured yet"
    else "${rate(with)} with, ${rate(without)} without"

private fun rate(value: Double): String = ((value * 100).toInt() / 100.0).toString()

@Composable
private fun Builds(rollout: Rollout) = Card {
    Heading(if (rollout.builds.size == 1) "One build" else "${rollout.builds.size} builds")
    for (build in rollout.builds) Row {
        Column(Modifier.weight(1f)) {
            Text(listOfNotNull(build.name, build.platform).joinToString(", "))
            Soft("${build.build}, ${(build.size + 512) / 1024} KB", small = true)
        }
        Text(
            "${build.devices} of ${build.eligible}" +
                if (build.failed > 0) ", ${build.failed} went back" else ""
        )
    }
}
