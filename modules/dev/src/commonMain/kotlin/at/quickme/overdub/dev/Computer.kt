package at.quickme.overdub.dev

import at.quickme.overdub.Module
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.UniversalUpdate
import kotlin.concurrent.Volatile
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout

/** The computer that runs `overdub dev`. Only it has the private half of [key]. */
internal class Computer(private val key: String) {
    @Volatile private var connected: Connected? = null
    private var iroh: Iroh? = null
    private var failures = 0

    // A connection only looks for new ways when the network changes, and it does not see a cable.
    private val way = Way(key) { connected?.close() }

    /**
     * The next update for [build] after the one with the hash [after]. Empty if there is none for a
     * while, null without the computer.
     */
    suspend fun updateAfter(
        build: String,
        after: Int,
        tools: DevTools? = null,
        transfer: DevTransfer? = null,
    ): ByteArray? =
        try {
            val computer = connected ?: connect()
            tellOutcomes(computer)
            transfer?.begin()
            val suffix =
                if (transfer != null) "\nui/2\n${transfer.state}"
                else if (tools != null && tagged) "\ntools/1\n$acknowledged" else ""
            val reply =
                withTimeout(SILENCE) { computer.ask("$build\n$after$suffix".encodeToByteArray()) }
            val pieces = ArrayList<ByteArray>()
            // A large update may take long on a slow way. Only silence means that nobody is there.
            while (true) {
                val piece =
                    withTimeout(SILENCE) { reply.read() }.takeIf { it.isNotEmpty() } ?: break
                pieces += piece
                transfer?.read(piece)
            }
            val bytes = joined(pieces)
            if (transfer != null) transfer.payload(bytes)
            else if (tools == null || bytes.isEmpty()) bytes else untag(bytes, tools)
        } catch (_: Gone) {
            forget()
        } catch (_: TimeoutCancellationException) {
            forget()
        }

    private val outcomes = MutableStateFlow(emptyList<String>())

    /** Goes ahead of every other question. The next one would say that the update is shown. */
    fun report(outcome: String) {
        outcomes.update { it + outcome }
    }

    /**
     * Again on the next connection if this one ends before there is an answer.
     *
     * @return the answer to the last one
     */
    private suspend fun tellOutcomes(computer: Connected): String {
        var answer = ""
        while (true) {
            val told = outcomes.value.firstOrNull() ?: return answer
            val reply = withTimeout(SILENCE) { computer.ask(told.encodeToByteArray()) }
            val pieces = ArrayList<ByteArray>()
            while (true) pieces +=
                withTimeout(SILENCE) { reply.read() }.takeIf { it.isNotEmpty() } ?: break
            answer = joined(pieces).decodeToString()
            // A crash can have added another one meanwhile.
            outcomes.update { it.drop(1) }
        }
    }

    /** What the update on the screen could not change. An older `overdub dev` says nothing. */
    suspend fun notes(): String? =
        try {
            connected?.let { tellOutcomes(it) }?.ifEmpty { null }
        } catch (_: Gone) {
            null
        } catch (_: TimeoutCancellationException) {
            null
        }

    private var failed = ""
    private var errors = ""

    /** What the compiler said in the failed build that the [state] names. Asks once for each. */
    suspend fun errorsOf(state: String): String? {
        if (state != failed) {
            errors = updateAfter(ERRORS, 0)?.decodeToString() ?: return null
            failed = state
        }
        return errors.ifEmpty { null }
    }

    private var tagged = true
    private var offered = "-"
    private var acknowledged = "-"

    /** Only advance after installation or refusal, never on a partial transfer. */
    fun acknowledge(update: ByteArray): Int {
        acknowledged = offered
        return update.contentHashCode()
    }

    private fun untag(bytes: ByteArray, tools: DevTools): ByteArray {
        val end = bytes.indexOf(10)
        if (end in 1..64 && bytes.decodeToString(0, end).startsWith("revision ")) {
            offered = bytes.decodeToString(9, end)
            tools.offered(offered)
            return bytes.copyOfRange(end + 1, bytes.size)
        }
        // An older host has no revision metadata. Keep ordinary polling working.
        tagged = false
        tools.offered("-")
        return bytes
    }

    private val cache = HashMap<String, ByteArray>()

    /**
     * A save can replace the index during a transfer. In that case ask again without acknowledging
     * the interrupted update. Keep at most one update's worth of pieces.
     */
    suspend fun load(bytes: ByteArray, host: OverdubHost, transfer: DevTransfer? = null): Module? {
        val index = UniversalUpdate.of(bytes)
        if (index == null) {
            transfer?.report(DevActivity(DevPhase.LINKING))
            return Overdub.parse(bytes, host)
        }
        val needed = index.required(host)
        cache.keys.retainAll(needed)
        val missing = needed.filterNot { it in cache }
        if (missing.isNotEmpty())
            transfer?.report(DevActivity(DevPhase.DOWNLOADING, 0f, downloadingPieces = true))
        for ((i, hash) in missing.withIndex()) {
            val part = updateAfter("${index.family}/$hash", 0)
            if (part == null || part.isEmpty()) return null
            cache[hash] = part
            transfer?.report(
                DevActivity(DevPhase.DOWNLOADING, (i + 1f) / missing.size, downloadingPieces = true)
            )
        }
        transfer?.report(DevActivity(DevPhase.LINKING))
        return index.load(host, cache::get)
    }

    private suspend fun connect(): Connected {
        val iroh = iroh ?: Iroh().also { iroh = it }
        val computer = withTimeout(SILENCE) { iroh.connect(key, way.address) }
        connected = computer
        failures = 0
        return computer
    }

    private fun forget(): ByteArray? {
        connected?.close()
        connected = null
        // Another run of `overdub dev` counts its builds from one again.
        failed = ""
        // A phone can take the sockets away from an app that sleeps.
        if (++failures % NEW_SOCKETS == 0) {
            iroh?.close()
            iroh = null
        }
        return null
    }

    fun close() {
        way.close()
        connected?.close()
        iroh?.close()
    }

    private fun joined(pieces: List<ByteArray>): ByteArray {
        val all = ByteArray(pieces.sumOf { it.size })
        var at = 0
        for (piece in pieces) {
            piece.copyInto(all, at)
            at += piece.size
        }
        return all
    }

    private companion object {
        /** Milliseconds. `overdub dev` answers after two seconds, even if nothing is new. */
        const val SILENCE = 6_000L
        const val NEW_SOCKETS = 3
        /** An older `overdub dev` answers nothing. */
        const val ERRORS = "errors/1"
    }
}
