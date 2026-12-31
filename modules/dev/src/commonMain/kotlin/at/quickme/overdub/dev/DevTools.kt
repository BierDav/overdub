package at.quickme.overdub.dev

import androidx.compose.runtime.mutableStateOf
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.Updates
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

/**
 * Start once per process, after the developer trusts the host and enters its one-use code. Call
 * [close] to disconnect. Query callbacks run on a worker and must read only non-sensitive state.
 * They must be fast, thread-safe and independent of a UI frame clock.
 */
class DevTools(
    internal val host: OverdubHost,
    pairingCode: String,
    platform: String,
    server: String = requireNotNull(host.devServer),
    root: String = "main",
    queries: Map<String, () -> JsonPrimitive> = emptyMap(),
) : AutoCloseable {
    internal val key = server.removePrefix("overdub://dev/")
    private val readers = queries.toMap()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val token = Uuid.random().toString()
    private val state = MutableStateFlow(State())
    // A drawWithContent observer reads this state. Even an update with no visible changes
    // needs a draw before the host may acknowledge the frame.
    private val drawRevision = mutableStateOf(state.value.installed)
    private val connection = MutableStateFlow("connecting")
    val status = connection.asStateFlow()

    init {
        require(isKey(key) && whyNoIroh() == null)
        require(pairingCode.length == 36 && valid(platform) && valid(root))
        require(readers.size <= 32 && readers.keys.all(::valid))
        val hello = buildJsonObject {
            put("token", token)
            put("code", pairingCode)
            put("build", host.hostId)
            put("platform", platform)
            put("root", root)
            put("queries", JsonArray(readers.keys.map(::JsonPrimitive)))
        }
        scope.launch { run(hello) }
    }

    private data class State(
        val offered: String? = null,
        val installed: String? = if (Overdub.active == null) "base" else null,
        val rendered: String? = null,
        val refused: String? = null,
        val lifecycle: String = "unknown",
        val sequence: Long = 0,
        val events: List<JsonObject> = emptyList(),
    ) {
        fun event(name: String, revision: String? = installed, trace: String? = null): State {
            val entry = buildJsonObject {
                if (trace != null) put("trace", trace)
                put("n", sequence + 1)
                put("type", name)
                put("revision", revision)
                put("time", Clock.System.now().toEpochMilliseconds())
            }
            return copy(sequence = sequence + 1, events = events.takeLast(31) + entry)
        }
    }

    /** Report a lifecycle transition even if the UI is stopped. */
    fun lifecycle(name: String) {
        require(valid(name))
        state.update { it.copy(lifecycle = name).event("lifecycle.$name") }
    }

    /** A fixed event name only. Never pass user data or exception messages. */
    fun event(name: String) {
        require(valid(name))
        state.update { it.event("app.$name") }
    }

    /** Report a caught failure without exporting exception messages. */
    fun failure(exception: Throwable) {
        val trace = Updates.describeCrash(exception).take(1024)
        state.update { it.event("failure", trace = trace) }
    }

    /** Call after drawing the registered root. A poll or recomposition is not a draw. */
    fun rendered() {
        val revision = drawRevision.value
        state.update {
            if (it.rendered == it.installed || revision != it.installed) it
            else it.copy(rendered = it.installed).event("rendered")
        }
    }

    internal fun offered(revision: String) {
        state.update { it.copy(offered = revision, refused = null).event("offered", revision) }
    }

    internal fun installed(restart: Boolean) {
        state.update {
            it.copy(installed = it.offered).event(if (restart) "restart" else "installed")
        }
        drawRevision.value = state.value.installed
    }

    internal fun refused(reason: String) {
        state.update { it.copy(refused = it.offered).event(reason, it.offered) }
    }

    /** The installed revision, not a newer one that was offered meanwhile, crashed and is gone. */
    internal fun crashed(exception: Throwable) {
        failure(exception)
        val crashed = state.value.installed
        restored()
        state.update { it.copy(refused = crashed).event("refused", crashed) }
    }

    internal fun restored() {
        state.update {
            it.copy(installed = if (Overdub.active == null) "base" else null).event("restored")
        }
        drawRevision.value = state.value.installed
    }

    private fun report(query: JsonObject?): JsonObject {
        val value = state.value
        return buildJsonObject {
            put("token", token)
            put("lifecycle", value.lifecycle)
            put("offered", value.offered)
            put("installed", value.installed)
            put("rendered", value.rendered)
            put("refused", value.refused)
            val ack = query?.get("ack")?.jsonPrimitive?.longOrNull ?: 0L
            val unsent = value.events.dropWhile { it.getValue("n").jsonPrimitive.long <= ack }
            // Even the largest entries must fit the transport cap after escaping.
            var budget = 20_000
            put(
                "events",
                JsonArray(
                    unsent.takeWhile {
                        budget -= it.toString().encodeToByteArray().size + 1
                        budget >= 0
                    }
                ),
            )
            val name = query?.get("query")?.jsonPrimitive?.contentOrNull
            if (name != null) {
                put("reply", query.getValue("id"))
                put("observedAt", Clock.System.now().toEpochMilliseconds())
                put("observedRevision", value.installed)
                val result =
                    try {
                        readers[name]?.invoke()
                    } catch (_: Exception) {
                        null
                    }
                if (
                    result != null &&
                        result.toString().length <= 1024 &&
                        state.value.installed == value.installed
                )
                    put("value", result)
            }
        }
    }

    private suspend fun run(hello: JsonObject) {
        var paired = false
        var query: JsonObject? = null
        while (currentCoroutineContext().isActive) {
            val endpoint = Iroh()
            var channel: Connected? = null
            val way = Way(key) { channel?.close() }
            try {
                val peer =
                    withTimeout(6000) { endpoint.connect(key, way.address, "overdub/tools/1") }
                channel = peer
                while (currentCoroutineContext().isActive) {
                    val packet = if (paired) report(query) else hello
                    val answer = withTimeout(6000) { ask(peer, packet) }
                    if ("error" in answer) {
                        connection.value = "refused"
                        return
                    }
                    paired = true
                    connection.value = "connected"
                    query = answer
                    if ("query" !in answer) delay(500)
                }
            } catch (_: Gone) {
                connection.value = "offline"
            } catch (_: TimeoutCancellationException) {
                connection.value = "offline"
            } finally {
                way.close()
                channel?.close()
                endpoint.close()
            }
            query = null
            delay(1000)
        }
    }

    private suspend fun ask(peer: Connected, message: JsonObject): JsonObject {
        val reply = peer.ask(message.toString().encodeToByteArray())
        val bytes = ByteArray(4096)
        var at = 0
        while (true) {
            val chunk = reply.read()
            if (chunk.isEmpty()) break
            if (chunk.size > bytes.size - at) throw Gone("oversized reply")
            chunk.copyInto(bytes, at)
            at += chunk.size
        }
        return try {
            Json.parseToJsonElement(bytes.decodeToString(0, at)).jsonObject
        } catch (e: IllegalArgumentException) {
            throw Gone("invalid tools reply", e)
        }
    }

    override fun close() {
        scope.cancel()
        connection.value = "stopped"
    }

    private fun valid(name: String) = name.matches(Regex("[a-zA-Z0-9._-]{1,48}"))
}
