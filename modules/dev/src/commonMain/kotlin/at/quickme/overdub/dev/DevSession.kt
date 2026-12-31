package at.quickme.overdub.dev

import androidx.compose.runtime.snapshotFlow
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.PatchError
import at.quickme.overdub.RequiresNewBuild
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** One connection lifetime. A disconnected host does not revoke the installed preview. */
internal class DevSession(
    private val host: OverdubHost,
    key: String,
    private val reloader: HotReloader,
    private val tools: DevTools?,
    private val status: (DevStatus) -> Unit,
    private val activity: ((DevActivity) -> Unit)?,
) {
    private val computer = Computer(key)
    private var result = DevStatus.CONNECTING
    private var reported = result
    private var last = 0
    private var screen = DevActivity(DevPhase.WAITING)

    private fun refuse(error: CrashedChange) {
        result = DevStatus.REFUSED
        val phase =
            when {
                error.isKept -> DevPhase.REFUSED
                !error.isBack -> DevPhase.CRASHED
                reloader.hasPreview -> DevPhase.RESTORED
                else -> DevPhase.BASE_RESTORED
            }
        screen = DevActivity(phase, reason = error.message)
        if (error.isStartValue) {
            // The version that failed was never installed, unlike one that crashes.
            tools?.failure(error.crash)
            tools?.refused("refused")
            if (!error.isKept) tools?.restored()
        } else tools?.crashed(error.crash)
        val now =
            when {
                error.isKept -> ". The version before it goes on."
                error.isBack -> ". An earlier version is back."
                else -> ""
            }
        println("[overdub] ${error.message}$now")
        error.crash.printStackTrace()
    }

    suspend fun run(paused: () -> Boolean) = coroutineScope {
        val ui = coroutineContext.minusKey(Job)
        val transfer = activity?.let { send -> DevTransfer { withContext(ui) { send(it) } } }
        val target =
            if (host.updateTarget == host.hostId) host.hostId
            else "${host.updateTarget}:${host.hostId}"
        val watching = launch {
            reloader.watch {
                refuse(it)
                reported = result
                status(result)
                activity?.invoke(screen)
            }
        }
        try {
            while (isActive) {
                if (paused()) snapshotFlow(paused).first { !it }
                val update =
                    withContext(Dispatchers.Default) {
                        computer.updateAfter(target, last, tools, transfer)
                    }
                if (paused()) continue
                val current =
                    when {
                        update == null -> {
                            activity?.invoke(DevActivity(DevPhase.DISCONNECTED))
                            DevStatus.DISCONNECTED
                        }
                        update.isEmpty() -> {
                            activity?.invoke(
                                when (transfer?.state?.substringBefore(':')) {
                                    "building" ->
                                        DevActivity(DevPhase.BUILDING, build = transfer.build)
                                    "failed" -> {
                                        val errors =
                                            withContext(Dispatchers.Default) {
                                                computer.errorsOf(transfer.state)
                                            }
                                        DevActivity(DevPhase.BUILD_FAILED, reason = errors)
                                    }
                                    else -> screen
                                }
                            )
                            result
                        }
                        else -> {
                            if (!applyUpdate(update, transfer)) {
                                delay(RETRY)
                                continue
                            }
                            last = computer.acknowledge(update)
                            activity?.invoke(screen)
                            if (result == DevStatus.ACTIVE) screen = DevActivity(DevPhase.LIVE)
                            result
                        }
                    }
                if (reported != current) {
                    reported = current
                    status(current)
                }
                if (update == null) delay(RETRY)
            }
        } finally {
            watching.cancel()
            computer.close()
        }
    }

    /** Do not acknowledge missing pieces. A later save may already have replaced this index. */
    private suspend fun applyUpdate(update: ByteArray, transfer: DevTransfer?): Boolean {
        if (update.contentEquals(NEEDS_BUILD)) {
            rejected(true, null)
            return true
        }
        try {
            val module = withContext(Dispatchers.Default) { computer.load(update, host, transfer) }
            if (module == null) return false
            activity?.invoke(DevActivity(DevPhase.APPLYING))
            var restarted = false
            reloader.show(module) {
                tools?.installed(it)
                restarted = it
            }
            result = DevStatus.ACTIVE
            screen = DevActivity(if (restarted) DevPhase.RESTARTED else DevPhase.APPLIED)
        } catch (e: CrashedChange) {
            refuse(e)
        } catch (e: PatchError) {
            rejected(e is RequiresNewBuild, e.message)
            println("[overdub] ${e.message}")
        }
        return true
    }

    private fun rejected(build: Boolean, reason: String?) {
        result = if (build) DevStatus.REQUIRES_NEW_BUILD else DevStatus.REFUSED
        tools?.refused(if (build) "requires_build" else "refused")
        screen = DevActivity(if (build) DevPhase.NEEDS_BUILD else DevPhase.REFUSED, reason = reason)
    }
}

private val NEEDS_BUILD = "!requires-new-build".encodeToByteArray()
private const val RETRY = 500L
