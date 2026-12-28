package at.quickme.overdub.cli

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*

internal class Events {
    private val entries = ArrayDeque<JsonObject>()
    @Volatile
    var cursor = 0L
        private set

    @Synchronized
    fun add(kind: String, details: JsonObject = obj()) {
        if (entries.size == 256) entries.removeFirst()
        entries.addLast(
            details.plusFields(
                "type" to kind,
                "cursor" to ++cursor,
                "time" to System.currentTimeMillis(),
            )
        )
    }

    @Synchronized
    fun after(request: JsonObject): JsonObject {
        val after = request.str("after")?.toLong() ?: 0
        require(after >= 0)
        return obj(
            "events" to JsonArray(entries.filter { it.need("cursor").toLong() > after }),
            "cursor" to cursor,
            "gap" to (after < cursor - entries.size || after > cursor),
        )
    }
}

internal class Revision(
    val id: String,
    val app: InstalledApp,
    val host: String,
    val bytes: ByteArray?,
    val attempt: Long,
    val functions: List<String>,
    val scene: SceneBase?,
) {
    fun describe() =
        obj(
            "id" to id,
            "target" to app.name,
            "build" to host,
            "base" to (bytes == null),
            "attempt" to attempt,
            "functions" to strings(functions),
            "scene" to (scene != null),
            "available" to true,
        )
}

/** Revisions belong to this checkout and base. A scene holds its revision past history eviction. */
internal class Revisions(private val key: String, apps: List<InstalledApp>, directory: File) {
    val events = Events()
    private var attempt = 0L
    private val bases = apps.mapNotNull { app ->
        app.host?.let { host ->
            Revision(
                id(app, host, null),
                app,
                host,
                null,
                0,
                emptyList(),
                SceneBase.read(app, host, directory),
            )
        }
    }
    private val retained = linkedMapOf<String, Revision>()

    fun begin() {
        events.add("building", obj("attempt" to ++attempt))
    }

    private fun id(app: InstalledApp, host: String, bytes: ByteArray?): String {
        val artifact = bytes?.let(::fingerprint) ?: "base"
        return fingerprint("$key\n${app.name}\n$host\n$artifact".toByteArray()).take(32)
    }

    @Synchronized
    fun line(line: String) {
        val type =
            when {
                line.contains("Change detected, executing build") -> return begin()
                line.startsWith("e: ") -> "compile_error"
                line.startsWith("BUILD FAILED") -> "build_failed"
                line.startsWith("BUILD SUCCESSFUL") -> "built"
                else -> return
            }
        events.add(
            type,
            obj(
                "attempt" to attempt,
                "diagnostic" to line.takeIf { type == "compile_error" }?.take(512),
            ),
        )
    }

    @Synchronized
    fun publish(
        app: InstalledApp,
        update: UpdateFile,
        bytes: ByteArray,
        names: List<String>,
    ): String {
        val host = update.universal?.reference ?: update.build
        val id = id(app, host, bytes)
        val scene = bases.find { it.app === app && it.host == host }?.scene
        retained.remove(id)
        retained[id] = Revision(id, app, host, bytes, attempt, names.take(100), scene)
        while (retained.size > 32) retained.remove(retained.keys.first())
        events.add(
            if (attempt == 0L) "cached" else "published",
            obj("attempt" to attempt, "revision" to id, "target" to app.name),
        )
        return id
    }

    fun base(host: String) = bases.firstOrNull { it.host == host }?.id

    @Synchronized fun find(id: String) = retained[id] ?: bases.find { it.id == id }

    @Synchronized
    fun list() = obj("revisions" to JsonArray((bases + retained.values).map(Revision::describe)))
}

internal class AgentHost(root: File, val checkout: String, apps: List<InstalledApp>) :
    AutoCloseable {
    private val directory = Files.createTempDirectory("overdub-scenes").toFile()
    val revisions = Revisions(checkout, apps, directory)
    val phones = Phones(revisions)
    private val scenes = Scenes(revisions, directory)
    private val socket = AgentSocket(root, ::answer)
    private val cleanup = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "agent cleanup").apply { isDaemon = true }
    }

    fun start() {
        socket.start()
        cleanup.scheduleWithFixedDelay(
            {
                scenes.reap()
                phones.reap()
            },
            5,
            5,
            TimeUnit.SECONDS,
        )
    }

    fun answer(request: JsonObject): JsonObject {
        val session = request.str("session")
        val response =
            when (val op = request.need("op")) {
                "list" -> obj("sessions" to JsonArray(phones.list() + scenes.list()))
                "revisions" -> revisions.list()
                "events" ->
                    when {
                        session == null -> revisions.events.after(request)
                        session.startsWith("scene-") -> scenes.events(session).after(request)
                        else -> phones.events(session).after(request)
                    }
                "pair" -> phones.pair()
                "scene start" -> scenes.start(request)
                else -> {
                    if (session == null) failAgent("missing_session")
                    if (session.startsWith("scene-")) scenes.command(session, op, request)
                    else phones.command(session, op, request)
                }
            }
        return response.plusFields("checkout" to checkout, "requestId" to request.str("requestId"))
    }

    override fun close() {
        cleanup.shutdownNow()
        socket.close()
        scenes.close()
        removeSessionFiles(directory)
    }
}

internal fun JsonObject.timeoutMs() =
    (str("timeout")?.toLong() ?: 5000L).also { require(it in 1..60_000) }
