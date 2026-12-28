package at.quickme.overdub.cli

import computer.iroh.BiStream
import computer.iroh.IrohException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** Only this protocol is reachable from iroh. Local CLI requests never go through it. */
internal class Phones(private val revisions: Revisions) {
    private val codes = mutableMapOf<String, Long>()
    private val paired = mutableMapOf<String, Phone>()

    @Synchronized
    fun pair(): JsonObject {
        reap()
        if (codes.size >= 32) failAgent("too_many_codes")
        val code = uid()
        codes[code] = now() + 120_000
        return obj("code" to code, "expiresInMs" to 120_000)
    }

    suspend fun serve(stream: BiStream) {
        try {
            withTimeoutOrNull(6000L) {
                val body = stream.recv().readToEnd(32_768u)
                val response =
                    try {
                        exchange(Json.parseToJsonElement(body.decodeToString()).jsonObject)
                    } catch (_: Exception) {
                        failure("refused")
                    }
                stream.send().run {
                    writeAll(response.toString().encodeToByteArray())
                    finish()
                }
            }
        } catch (_: IrohException) {
            // The process may have gone to sleep between the request and its reply.
        }
    }

    @Synchronized
    fun exchange(message: JsonObject): JsonObject {
        val token = message.need("token")
        require(token.length == 36)
        val current = paired[token]
        if (current == null) {
            val code = message.need("code")
            if ((codes.remove(code) ?: failAgent("refused")) <= now() || paired.size >= 64)
                failAgent("refused")
            paired[token] = Phone(message, revisions)
            return obj("paired" to true)
        }
        if (current.expires <= now()) failAgent("expired")
        if ("code" in message) return obj("paired" to true)
        return current.update(message)
    }

    @Synchronized
    fun reap() {
        codes.values.removeIf { it <= now() }
        paired.values.removeIf { it.expires <= now() }
    }

    @Synchronized fun list() = paired.values.map { it.status() }

    @Synchronized
    private fun get(id: String) =
        paired.values.find { it.id == id && it.expires > now() } ?: failAgent("no_session")

    fun events(id: String) = get(id).events

    fun command(id: String, op: String, request: JsonObject): JsonObject {
        val phone = get(id)
        return when (op) {
            "status" -> phone.status()
            "revoke" ->
                synchronized(this) {
                    paired.values.remove(phone)
                    phone.revoke()
                    obj("revoked" to id)
                }
            "query" -> phone.query(request)
            "wait" -> phone.awaitRevision(request)
            else -> failAgent("unsupported")
        }
    }
}

internal fun now() = System.nanoTime() / 1_000_000

private class Phone(hello: JsonObject, private val revisions: Revisions) {
    val id = "app-" + uid()
    val events = Events()
    private val build = hello.need("build").take(128)
    private val platform = hello.need("platform").take(40)
    private val root = hello.need("root").take(64)
    private val queries =
        hello.getValue("queries").jsonArray.map { it.jsonPrimitive.content.take(64) }.take(32)
    private var last = now()
    private var sequence = 0L
    private var lifecycle = "unknown"
    private var installed: String? = null
    private var rendered: String? = null
    private var offered: String? = null
    private var refused: String? = null
    private var change = CompletableFuture<Unit>()

    private class Query(val name: String) {
        val id = uid()
        val result = CompletableFuture<JsonObject>()
    }

    private val pending = ArrayDeque<Query>()
    @Volatile
    var expires = last + 3_600_000L
        private set

    private fun revision(value: String?) =
        when (value) {
            "base" -> revisions.base(build)
            null,
            "-" -> null
            else -> value.take(64)
        }

    @Synchronized
    fun update(message: JsonObject): JsonObject {
        last = now()
        lifecycle = message.need("lifecycle").take(64)
        offered = revision(message.str("offered"))
        installed = revision(message.str("installed"))
        rendered = revision(message.str("rendered"))
        refused = revision(message.str("refused"))
        for (item in message.getValue("events").jsonArray) {
            val event = item.jsonObject
            val n = event.need("n").toLong()
            if (n <= sequence) continue
            if (n != sequence + 1) events.add("gap")
            sequence = n
            val rev = revision(event.str("revision"))
            events.add(
                event.need("type").take(64),
                obj(
                    "revision" to rev,
                    "attempt" to rev?.let { revisions.find(it)?.attempt },
                    "observedAt" to event.str("time")?.toLong(),
                    "trace" to event.str("trace")?.take(1024),
                ),
            )
        }
        val head = pending.firstOrNull()
        if (head != null && head.id == message.str("reply")) {
            val value = message["value"] as? JsonPrimitive
            head.result.complete(
                if (value == null) failure("query_failed")
                else
                    obj(
                        "value" to value,
                        "installed" to revision(message.str("observedRevision")),
                        "observedAt" to message.str("observedAt")?.toLong(),
                        "session" to id,
                    )
            )
            pending.removeFirst()
        }
        change.complete(Unit)
        change = CompletableFuture()
        val next = pending.firstOrNull()
        return obj("ack" to sequence, "query" to next?.name, "id" to next?.id)
    }

    @Synchronized
    fun revoke() {
        expires = now()
        pending.forEach { it.result.complete(failure("offline")) }
        pending.clear()
        change.complete(Unit)
    }

    @Synchronized
    fun status(): JsonObject {
        val age = now() - last
        return obj(
            "kind" to "app",
            "session" to id,
            "build" to build,
            "platform" to platform,
            "root" to root,
            "queries" to strings(queries),
            "operations" to strings(listOf("status", "events", "wait", "query")),
            "offered" to offered,
            "installed" to installed,
            "rendered" to rendered,
            "refused" to refused,
            "ageMs" to age,
            "live" to (age < 4000 && expires > now()),
            "lifecycle" to lifecycle,
            "cursor" to events.cursor,
        )
    }

    fun query(request: JsonObject): JsonObject {
        val q = Query(request.need("name"))
        synchronized(this) {
            if (q.name !in queries) failAgent("unsupported")
            if (status().str("live") != "true") failAgent("offline")
            if (pending.size >= 32) failAgent("busy")
            pending.add(q)
        }
        return try {
            q.result.get(request.timeoutMs(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            failure("timeout")
        } finally {
            synchronized(this) { pending.remove(q) }
        }
    }

    fun awaitRevision(request: JsonObject): JsonObject {
        val deadline = now() + request.timeoutMs()
        val revision = request.need("revision")
        val phase = request.need("phase")
        require(phase in setOf("offered", "installed", "rendered"))
        var seen = false
        while (true) {
            val (state, tick) = synchronized(this) { status() to change }
            val error =
                when {
                    state.str("live") != "true" -> "offline"
                    state.str(phase) == revision -> return state
                    state.str("refused") == revision -> "refused"
                    seen && state.str("offered") != revision -> "superseded"
                    now() >= deadline -> "timeout"
                    else -> null
                }
            if (error != null) return state.plusFields("error" to error)
            seen = seen || state.str("offered") == revision
            try {
                tick.get((deadline - now()).coerceIn(1, 4000), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                continue
            }
        }
    }
}
