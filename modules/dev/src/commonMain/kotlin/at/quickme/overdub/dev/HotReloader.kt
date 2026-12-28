package at.quickme.overdub.dev

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ControlledComposition
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.invalidateGroupsWithKey
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import at.quickme.overdub.Group
import at.quickme.overdub.Module
import at.quickme.overdub.NeedsRestart
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.Seen
import at.quickme.overdub.overdubFresh

/**
 * Shows an update in the running UI and keeps as much of its state as it can.
 *
 * @param restart starts the whole UI again, for updates that replace classes
 */
class HotReloader
internal constructor(
    private val host: OverdubHost,
    private val composition: ControlledComposition,
    private val restart: () -> Unit,
) {
    /** A composable function that looks different now. Null is the version in the installed app. */
    private class Change(old: Group?, new: Group?) {
        private val any = checkNotNull(new ?: old)
        val key = any.key
        val entry = any.entry
        private val calls = new?.calls ?: any.installedCalls
        private val oldCalls = old?.calls ?: any.installedCalls

        /** The function can continue with the values that Compose keeps for it. */
        val keepsState =
            entry >= 0 && (new?.slots ?: any.installedSlots) == (old?.slots ?: any.installedSlots)

        /** Arguments of calls that changed. Compose may take them for constant. */
        val freshCalls = calls.keys.filter { calls[it] != oldCalls[it] }

        /** Only a function in the update can tell others that a constant changed. */
        val needsUpdate = freshCalls.any { it in oldCalls }
    }

    /** On the UI thread, with a frame clock. The [update] has to come from the mode `dev`. */
    suspend fun show(update: Module) = show(update) {}

    internal suspend fun show(update: Module, installed: (Boolean) -> Unit) {
        val before = Overdub.active?.groups.orEmpty().associateBy { it.key }
        try {
            Overdub.install(update, live = true)
        } catch (_: NeedsRestart) {
            // objects of the old classes may be alive, but none in the new UI
            Overdub.install(update, live = true, force = true)
            installed(true)
            restart()
            return
        }
        installed(false)
        val after = update.groups.associateBy { it.key }
        val inUpdate = update.entries.filterIndexed { i, _ -> i % 2 == 0 }.toSet()
        val (light, full) =
            (before.keys + after.keys)
                .filter { before[it]?.code != after[it]?.code }
                .map { Change(before[it], after[it]) }
                .partition { it.keepsState && (!it.needsUpdate || it.entry in inUpdate) }
        // Compose builds these groups anew, and they lose their state
        full.forEach { invalidateGroupsWithKey(it.key) }
        if (light.isEmpty()) return

        val seen = Seen(host)
        try {
            seen.start()
            overdubFresh = light.flatMapTo(HashSet()) { it.freshCalls }
            composition.invalidateAll()
            // the first frame runs the functions again, the second one starts after that
            repeat(2) { withFrameNanos {} }
        } finally {
            seen.stop()
            overdubFresh = null
        }
        // What did not run is not on the screen, or in a composition of its own like the rows of a
        // LazyColumn, which only this reaches.
        light.filterNot { it.entry in seen }.forEach { invalidateGroupsWithKey(it.key) }
    }
}

/**
 * For everything that is composed after this call at the same place.
 *
 * @param restart has to start all of that again
 */
@OptIn(InternalComposeApi::class)
@Composable
fun rememberHotReloader(host: OverdubHost, restart: () -> Unit): HotReloader {
    // Compose does not note how to run a function again that reads no state. With this it does, as
    // for its layout inspector.
    currentComposer.collectParameterInformation()
    val composition = currentComposer.composition
    return remember(host, composition) { HotReloader(host, composition, restart) }
}
