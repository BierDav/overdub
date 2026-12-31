package at.quickme.overdub.dev

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ControlledComposition
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.clearCompositionErrors
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.invalidateGroupsWithKey
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.runtime.tooling.CompositionRegistrationObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.withFrameNanos
import at.quickme.overdub.Group
import at.quickme.overdub.Module
import at.quickme.overdub.NeedsRestart
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.PatchError
import at.quickme.overdub.Seen
import at.quickme.overdub.Updates
import at.quickme.overdub.overdubFresh
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shows an update in the running UI, in [Content], and keeps as much of its state as it can. */
@OptIn(ComposeToolingApi::class, ExperimentalCoroutinesApi::class)
class HotReloader
internal constructor(
    private val host: OverdubHost,
    private val restart: Restart,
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

    private val turn = Mutex()

    /** The UI of the app. It starts again if an update replaces classes. */
    @Composable fun Content(content: @Composable () -> Unit) = restart.Content(content)

    /** Without anything that it has remembered or saved. */
    internal fun startAgain() = restart.startAgain(null)

    // What ran before the first update, the update that this has installed, and what it replaced.
    private var base: Module? = null
    private var showing: Module? = null
    private var previous: Module? = null
    internal val hasPreview: Boolean
        get() = showing != null

    /**
     * On the UI thread, with a frame clock. The [update] has to come from the mode `dev`. If the UI
     * crashes with it or a top-level value cannot start, the version before it comes back and this
     * throws [CrashedChange]. True if the whole UI had to start again.
     */
    suspend fun show(update: Module): Boolean {
        val before = restart.start
        show(update) {}
        return restart.start !== before
    }

    internal suspend fun show(update: Module, installed: (Boolean) -> Unit) = turn.withLock {
        val first = attempt(update, keepSaved = true, installed) ?: return@withLock
        // A second attempt would only repeat what the start values did before one of them failed.
        if (first.isStartValue) throw first
        // State that an older version saved can be the reason. It is gone after one attempt.
        val second = attempt(update, keepSaved = false, installed) ?: return@withLock
        // An initializer that failed in the first attempt, or can run only once, now says only
        // that.
        val isRepeat = second.isStartValue || first.crash is Error && second.crash is Error
        val reason = if (isRepeat) first else second
        throw CrashedChange(reason.crash, second.isBack, trace = reason.trace)
    }

    private suspend fun attempt(
        update: Module,
        keepSaved: Boolean,
        installed: (Boolean) -> Unit,
    ): CrashedChange? {
        val before = Overdub.active
        if (showing == null) base = before
        val crashed = crash() != null
        // Also makes Compose keep the next crash instead of ending the app.
        if (crashed) clearCompositionErrors() else rerunCrashed()
        try {
            switch(update, keepSaved && !crashed, installed)
        } catch (e: StartValueFailed) {
            val trace = Updates.describeCrash(e.reason)
            val isBack = undo(before)
            val isKept = isBack && Overdub.active === before
            return CrashedChange(e.reason, isBack, isStartValue = true, isKept, trace)
        }
        // Compose drops what it had to run when it crashes, and a changed group that is not on the
        // screen does not bring it back.
        if (crashed) invalidateCompositions()
        val crash = drawn()
        if (crash != null) {
            val trace = Updates.describeCrash(crash)
            return CrashedChange(crash, goBack(before), trace = trace)
        }
        previous = before
        return null
    }

    /**
     * Until it is cancelled: goes back to the version before if the UI crashes later on, for
     * example on a screen that was not open when the change came.
     */
    suspend fun watch(onCrash: (CrashedChange) -> Unit) {
        crashes().collect {
            turn.withLock {
                val crash = crash() ?: return@withLock
                if (showing == null || Overdub.active !== showing) return@withLock
                val trace = Updates.describeCrash(crash)
                val isBack = goBack(previous)
                previous = base
                onCrash(CrashedChange(crash, isBack, trace = trace))
            }
        }
    }

    /** Back to what ran before the first update. False if something else runs already. */
    internal fun restore(): Boolean {
        if (showing == null || Overdub.active !== showing) return false
        showing = null
        Overdub.uninstall(force = true)
        base?.let { Overdub.install(it) }
        return true
    }

    /**
     * The UI has not seen the version whose start value failed, so it can go on with everything
     * that Compose keeps. False if it crashes.
     */
    private suspend fun undo(before: Module?): Boolean {
        try {
            install(before, force = true)
        } catch (_: StartValueFailed) {
            // It worked once. A library may allow that only one time.
            return goBack(base)
        }
        invalidateCompositions()
        return drawn() == null || goBack(before)
    }

    /** False if the UI crashes with every version. [to] can have the same mistake. */
    private suspend fun goBack(to: Module?): Boolean {
        val versions = listOf(to, base).distinct()
        for (version in versions) {
            clearCompositionErrors()
            try {
                switch(version, keepSaved = false) {}
            } catch (_: StartValueFailed) {
                // Compose still has what the version that crashed remembers.
                break
            }
            clearCompositionErrors()
            invalidateCompositions()
            if (drawn() == null) return true
        }
        // What Compose kept may not fit any more. A restart can also hide a mistake until the next
        // tap, so it comes last.
        for (version in versions) {
            clearCompositionErrors()
            try {
                install(version, force = true)
            } catch (_: StartValueFailed) {
                continue
            }
            restart.startAgain(null)
            if (drawn() == null) return true
        }
        return false
    }

    /**
     * The code of the app ran and threw. The version is active, but only with some of its values.
     */
    private class StartValueFailed(val reason: Throwable) : Exception(reason)

    private fun install(version: Module?, force: Boolean) {
        try {
            if (version == null) Overdub.uninstall(force)
            else Overdub.install(version, live = true, force = force)
        } catch (e: NeedsRestart) {
            throw e
        } catch (e: PatchError) {
            throw e
        } catch (e: Throwable) {
            // An initializer that fails throws an Error.
            throw StartValueFailed(e)
        }
        showing = version.takeIf { it !== base }
    }

    /** Waits until Compose has run what changed. The reason if it crashed, null if not. */
    private suspend fun drawn(): Throwable? {
        // before the layout, which can still have content that crashes
        Snapshot.sendApplyNotifications()
        coroutineScope {
            // After a crash there may be no more frames.
            val frames = launch { repeat(2) { withFrameNanos {} } }
            val crash = launch { crashes().first { it != null } }
            select {
                frames.onJoin {}
                crash.onJoin {}
            }
            coroutineContext.cancelChildren()
        }
        if (crash() == null) rerunCrashed()
        return crash()
    }

    /** Null is the installed app. */
    private suspend fun switch(to: Module?, keepSaved: Boolean, installed: (Boolean) -> Unit) {
        val before = Overdub.active?.groups.orEmpty().associateBy { it.key }
        try {
            install(to, force = false)
        } catch (_: NeedsRestart) {
            // objects of the old classes may be alive, but none in the new UI
            val saved = if (keepSaved) restart.plainValues() else null
            install(to, force = true)
            installed(true)
            restart.startAgain(saved)
            return
        }
        installed(false)
        val after = to?.groups.orEmpty().associateBy { it.key }
        val inUpdate = to?.entries?.filterIndexed { i, _ -> i % 2 == 0 }.orEmpty().toSet()
        val (light, full) =
            (before.keys + after.keys)
                .filter { before[it]?.code != after[it]?.code }
                .map { Change(before[it], after[it]) }
                .partition { it.keepsState && (!it.needsUpdate || it.entry in inUpdate) }
        // Compose builds these groups anew, and they lose their state
        full.forEach { invalidateGroupsWithKey(it.key) }
        if (light.isEmpty()) return

        val seen = Seen(host)
        val crash =
            try {
                seen.start()
                overdubFresh = light.flatMapTo(HashSet()) { it.freshCalls }
                invalidateCompositions()
                // the first frame runs the functions again, the second one starts after that
                drawn()
            } finally {
                seen.stop()
                overdubFresh = null
            }
        if (crash != null) return
        // What did not run is not on the screen.
        light.filterNot { it.entry in seen }.forEach { invalidateGroupsWithKey(it.key) }
    }

    /**
     * Compose runs the content again that crashed, at once and with its old values. That is only
     * right once the new version is there: a crash in it stops everything else.
     */
    private fun rerunCrashed() = invalidateGroupsWithKey(NO_GROUP)

    private fun crash(): Throwable? =
        Recomposer.runningRecomposers.value.firstNotNullOfOrNull { it.errorState.value?.cause }

    private fun crashes(): Flow<Throwable?> =
        Recomposer.runningRecomposers.flatMapLatest { all ->
            combine(all.map { it.errorState }) { states ->
                states.firstNotNullOfOrNull { it?.cause }
            }
        }

    private companion object {
        /** Compose's keys come from the source code. This is none of them. */
        const val NO_GROUP = Int.MIN_VALUE
    }
}

/**
 * Makes everything on the screen run again and keeps its state. A popup, a dialog, a row of a
 * LazyColumn and the content of a Scaffold are compositions of their own, which the one around them
 * does not reach.
 */
@OptIn(ExperimentalComposeRuntimeApi::class)
internal fun invalidateCompositions() {
    val all = ArrayList<ControlledComposition>()
    val collect =
        object : CompositionRegistrationObserver {
            // Compose holds a lock while it calls this, once for each composition that is alive.
            override fun onCompositionRegistered(composition: ObservableComposition) {
                if (composition is ControlledComposition) all += composition
            }

            override fun onCompositionUnregistered(composition: ObservableComposition) = Unit
        }
    for (recomposer in Recomposer.runningRecomposers.value) recomposer.observe(collect)?.dispose()
    all.forEach { it.invalidateAll() }
}

/**
 * The UI cannot run with this change, or a top-level value threw while it started.
 *
 * @property isBack an earlier version is on the screen again. If not, the UI crashes with that, too
 */
class CrashedChange
internal constructor(
    internal val crash: Throwable,
    val isBack: Boolean,
    internal val isStartValue: Boolean = false,
    /** The version before it never left the screen. */
    internal val isKept: Boolean = false,
    /** The runtime knows the functions only until the next crash, also one of another version. */
    internal val trace: String,
) :
    Exception(
        (if (isStartValue) "a start value failed" else "the UI crashed") +
            // An initializer that failed wraps the reason in an Error without a text.
            " with the change: ${if (crash is Error) crash.cause ?: crash else crash}",
        crash,
    ) {
    constructor(
        crash: Throwable,
        isBack: Boolean,
    ) : this(crash, isBack, trace = Updates.describeCrash(crash))
}

/** For everything in its [HotReloader.Content], which has to stand in the same composition. */
@OptIn(InternalComposeApi::class)
@Composable
fun rememberHotReloader(host: OverdubHost): HotReloader {
    // Compose does not note how to run a function again that reads no state. With this it does, as
    // for its layout inspector.
    currentComposer.collectParameterInformation()
    val composition = currentComposer.composition
    val restart = rememberRestart()
    return remember(host, composition, restart) { HotReloader(host, restart) }
}
