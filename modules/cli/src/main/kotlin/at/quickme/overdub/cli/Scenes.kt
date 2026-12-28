package at.quickme.overdub.cli

import java.io.*
import java.util.concurrent.*
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.deleteRecursively
import kotlinx.serialization.json.*

/** A fixture may have left links to files outside the session. Never follow them on cleanup. */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
internal fun removeSessionFiles(folder: File) {
    try {
        folder.toPath().deleteRecursively()
    } catch (e: IOException) {
        System.err.println("Cannot remove agent directory $folder: ${e.message}")
    }
}

internal class Scenes(private val revisions: Revisions, private val directory: File) :
    AutoCloseable {
    private val sessions = ConcurrentHashMap<String, Scene>()
    private val resources = ConcurrentHashMap<String, String>()
    private val capacity = Semaphore(12)

    fun list() = sessions.values.map { it.status() }

    fun events(id: String) = sessions[id]?.events ?: failAgent("no_session")

    fun start(request: JsonObject): JsonObject {
        val revision = revisions.find(request.need("revision")) ?: failAgent("no_revision")
        val base = revision.scene ?: failAgent("no_scene")
        val fixture = request.need("fixture")
        val lease = request.need("lease")
        if (!capacity.tryAcquire()) failAgent("busy")
        val id = "scene-" + uid()
        val home = directory.resolve(id)
        var scene: Scene? = null
        try {
            check(home.mkdir())
            scene =
                Scene(id, revision, fixture, lease, home, base.launch(home, fixture, revision.host))
            val ready = scene.ready()
            ready.str("error")?.let { failAgent(it) }
            val resource = ready.str("resource")
            if (resource != null && resources.putIfAbsent(resource, id) != null)
                failAgent("resource_busy")
            val result = scene.start()
            if ("error" in result) failAgent(result.need("error"))
            sessions[id] = scene
            return scene.status()
        } finally {
            if (sessions[id] == null) {
                scene?.close()
                resources.values.remove(id)
                removeSessionFiles(home)
                capacity.release()
            }
        }
    }

    private fun remove(scene: Scene) {
        if (sessions.remove(scene.id, scene)) {
            scene.close()
            resources.values.remove(scene.id)
            capacity.release()
        }
    }

    fun command(id: String, op: String, request: JsonObject): JsonObject {
        val scene = sessions[id] ?: failAgent("no_session")
        val reply = scene.command(op, request, revisions)
        if (op == "scene stop" && "error" !in reply) remove(scene)
        return reply
    }

    fun reap() = sessions.values.filter { it.expired() }.forEach(::remove)

    override fun close() = sessions.values.toList().forEach(::remove)
}

/** All writes and lease changes pass through the same lock. Readers never rotate a lease. */
internal class Control(private var owner: String, private val clock: () -> Long = ::now) {
    private var until = clock() + LEASE
    private val spent = mutableMapOf<String, String>()
    private val outcomes = linkedMapOf<String, JsonObject>()

    fun remaining() = (until - clock()).coerceAtLeast(0)

    fun run(request: JsonObject, action: () -> JsonObject): JsonObject {
        val token = request.need("lease")
        val op = request.need("op")
        if (op == "claim") {
            if (remaining() > 0) return failure("session_busy").plusFields("retryMs" to remaining())
            owner = token
            until = clock() + LEASE
            return obj("leaseMs" to remaining())
        }
        if (owner != token || remaining() == 0L) failAgent("invalid_lease")
        if (op == "renew" || op == "release") {
            until = if (op == "renew") clock() + LEASE else clock()
            return obj("leaseMs" to remaining())
        }
        val id = request.need("requestId")
        require(id.length in 1..128)
        val hash = fingerprint(request.toString().encodeToByteArray())
        if (id in spent) {
            if (spent[id] != hash) failAgent("request_conflict")
            return outcomes[id] ?: failure("unknown_outcome")
        }
        if (spent.size >= 10000) failAgent("session_full")
        spent[id] = hash
        val answer =
            try {
                action()
            } catch (e: AgentFailure) {
                failure(e.code)
            }
        outcomes[id] = answer
        while (outcomes.size > 32) outcomes.remove(outcomes.keys.first())
        return answer
    }

    private companion object {
        const val LEASE = 300_000L
    }
}

private class Scene(
    val id: String,
    private var revision: Revision,
    private val fixture: String,
    lease: String,
    private val home: File,
    private val process: Process,
) : AutoCloseable {
    private val lock = ReentrantLock()
    private val control = Control(lease)
    val events = Events()
    private val output = DataOutputStream(process.outputStream)
    private val input = DataInputStream(process.inputStream)
    private val io = Executors.newSingleThreadExecutor { task ->
        Thread(task, "scene $id").apply { isDaemon = true }
    }
    private var used = now()
    private var closed = false
    private var capabilities = obj()

    fun status() = lock.withLock {
        obj(
            "session" to id,
            "kind" to "scene",
            "platform" to "jvm",
            "fixture" to fixture,
            "build" to revision.host,
            "installed" to revision.id,
            "rendered" to revision.id,
            "target" to revision.app.name,
            "live" to process.isAlive,
            "leaseMs" to control.remaining(),
            "cursor" to events.cursor,
            "capabilities" to capabilities,
        )
    }

    fun ready(): JsonObject = exchange(null).also { capabilities = it }

    fun start() = apply(revision)

    fun expired() = lock.withLock {
        !process.isAlive || (control.remaining() == 0L && now() - used > 600_000)
    }

    private inline fun locked(deadline: Long, action: () -> JsonObject): JsonObject {
        if (!lock.tryLock(deadline - now(), TimeUnit.MILLISECONDS)) failAgent("timeout")
        try {
            if (now() >= deadline) failAgent("timeout")
            if (closed || !process.isAlive) failAgent("offline")
            used = now()
            return action()
        } finally {
            lock.unlock()
        }
    }

    fun command(op: String, request: JsonObject, revisions: Revisions): JsonObject {
        val deadline = now() + request.timeoutMs()
        if (op == "wait") return await(request, deadline)
        return locked(deadline) {
            if (op == "status") return@locked status()
            val clean = JsonObject(request - "lease")
            if (op == "snapshot" || op == "query") return@locked stamp(exchange(clean))
            control.run(request) {
                when (op) {
                    "scene stop" -> {
                        closed = true
                        obj("stopped" to id)
                    }
                    "scene apply" -> {
                        val next =
                            revisions.find(request.need("revision")) ?: failAgent("no_revision")
                        if (next.scene !== revision.scene || next.host != revision.host)
                            failAgent("incompatible_revision")
                        apply(next)
                    }
                    "press",
                    "set-text",
                    "scroll",
                    "invoke" -> {
                        val result =
                            exchange(
                                clean.plusFields("timeout" to (deadline - now()).coerceAtLeast(1))
                            )
                        events.add(
                            op,
                            obj(
                                "revision" to revision.id,
                                "error" to result.str("error"),
                                "dispatched" to result["dispatched"],
                            ),
                        )
                        stamp(result)
                    }
                    else -> failure("unsupported")
                }
            }
        }
    }

    private fun apply(next: Revision): JsonObject {
        val patch = home.resolve("update.ovd")
        next.bytes?.let { patch.writeBytes(it) }
        val result =
            exchange(obj("op" to "apply", "revision" to next.id, "update" to (next.bytes != null)))
        if ("error" !in result) revision = next
        events.add(
            if ("error" in result) "refused" else "rendered",
            obj("revision" to next.id, "attempt" to next.attempt),
        )
        return stamp(result)
    }

    private fun stamp(reply: JsonObject) =
        reply.plusFields(
            "session" to id,
            "cursor" to events.cursor,
            "revision" to revision.id,
            "live" to process.isAlive,
        )

    private fun await(request: JsonObject, deadline: Long): JsonObject {
        val text = request.str("text")
        val target = request.str("revision")
        require(text != null || target != null)
        require(request.str("phase") in listOf(null, "installed", "rendered"))
        do {
            val last =
                locked(deadline) {
                    if (text == null) status()
                    else stamp(exchange(obj("op" to "snapshot"), deadline))
                }
            if ("error" in last) return last
            val matches =
                (target == null || target == (last.str("revision") ?: last.str("rendered"))) &&
                    (text == null ||
                        last.getValue("nodes").jsonArray.any { it.jsonObject.str("label") == text })
            if (now() >= deadline) return last.plusFields("error" to "timeout")
            if (matches) return last
            Thread.sleep((deadline - now()).coerceIn(0, 40))
        } while (true)
    }

    /** A failed or hung worker can't retain control or answer a future request out of order. */
    private fun exchange(message: JsonObject?, readDeadline: Long? = null): JsonObject {
        val future =
            io.submit(
                Callable {
                    if (message != null) output.packet(message)
                    input.packet(MAX_REPLY)
                }
            )
        return try {
            val budget =
                if (readDeadline != null) readDeadline - now()
                else (message?.timeoutMs() ?: 10000) + 5000
            future.get(budget, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            if (readDeadline != null && e is TimeoutException) {
                // Skip a queued read. If already sent, the serial I/O thread drains its reply.
                future.cancel(false)
                return failure("timeout")
            }
            process.destroyForcibly()
            failAgent(if (message == null) "scene_failed" else "unknown_outcome")
        }
    }

    override fun close() {
        lock.withLock {
            closed = true
            io.shutdownNow()
            try {
                process.outputStream.close()
                if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            } catch (_: IOException) {
                process.destroyForcibly().waitFor()
            } finally {
                removeSessionFiles(home)
            }
        }
    }
}
