@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package at.quickme.overdub.scene

import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.PatchError
import at.quickme.overdub.dev.CrashedChange
import at.quickme.overdub.dev.HotReloader
import at.quickme.overdub.dev.rememberHotReloader
import java.io.*
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

/** A test-only, self-contained view of the app. Use synthetic data, including for images. */
class SceneFixture(
    val name: String,
    val width: Int = 390,
    val height: Int = 844,
    val density: Float = 1f,
    val resource: String? = null,
    val allowCapture: () -> Boolean,
    val queries: Map<String, () -> JsonPrimitive> = emptyMap(),
    val actions: Map<String, (JsonObject) -> Unit> = emptyMap(),
    val content: @Composable () -> Unit,
) {
    init {
        require(width in 1..4096 && height in 1..4096 && density in 0.1f..10f)
    }
}

/** Desktop main entry point. The host starts a fresh process for every fixture. */
fun runScene(args: Array<String>, host: OverdubHost, vararg fixtures: SceneFixture) {
    val input = DataInputStream(System.`in`)
    val output = DataOutputStream(System.out)
    System.setOut(System.err)
    val fixture = fixtures.singleOrNull { it.name == args.firstOrNull() }
    if (fixture == null || args.getOrNull(1) != host.hostId) {
        output.reply(problem(if (fixture == null) "no_fixture" else "incompatible_revision"))
        return
    }
    output.reply(
        buildJsonObject {
            put("resource", fixture.resource)
            put("queries", JsonArray(fixture.queries.keys.map(::JsonPrimitive)))
            put("actions", JsonArray(fixture.actions.keys.map(::JsonPrimitive)))
        }
    )
    // Wait for the host to reserve any exclusive resource before composing the app.
    val first = input.request() ?: return
    // Install before ImageComposeScene can run any initializers or startup effects.
    if (first.str("update") == "true") {
        try {
            Overdub.install(parseUpdate(host), live = true, force = true)
        } catch (_: PatchError) {
            output.reply(problem("incompatible_revision"))
            return
        }
    }
    runBlocking {
        val scene = Runner(host, fixture, this)
        try {
            output.reply(scene.rendered(false))
            val messages = Channel<JsonObject>(1)
            launch(Dispatchers.IO) {
                try {
                    while (true) messages.send(input.request() ?: break)
                } finally {
                    messages.close()
                }
            }
            while (true) {
                val next = messages.tryReceive()
                when {
                    next.isClosed -> break
                    next.isSuccess -> output.reply(scene.process(next.getOrThrow()))
                    scene.busy() -> {
                        scene.draw()
                        delay(16)
                    }
                    else -> delay(40)
                }
            }
        } finally {
            scene.close()
        }
    }
}

private fun parseUpdate(host: OverdubHost) = Overdub.parse(File("update.ovd").readBytes(), host)

private fun DataInputStream.request(): JsonObject? {
    val n =
        try {
            readInt()
        } catch (_: EOFException) {
            return null
        }
    require(n in 1..131072)
    val bytes = ByteArray(n)
    readFully(bytes)
    return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
}

private fun DataOutputStream.reply(value: JsonObject) {
    val bytes = value.toString().encodeToByteArray()
    if (bytes.size > 16 * 1024 * 1024) {
        reply(problem("oversized"))
        return
    }
    writeInt(bytes.size)
    write(bytes)
    flush()
}

internal fun problem(code: String) = buildJsonObject { put("error", code) }

internal fun JsonObject.str(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull

private class Runner(
    private val host: OverdubHost,
    private val fixture: SceneFixture,
    scope: CoroutineScope,
) {
    private lateinit var reloader: HotReloader
    private lateinit var ui: CoroutineScope
    private var restart by mutableIntStateOf(0)
    private val scene =
        ImageComposeScene(
            fixture.width,
            fixture.height,
            Density(fixture.density),
            scope.coroutineContext,
        ) {
            ui = rememberCoroutineScope()
            reloader = rememberHotReloader(host) { restart++ }
            key(restart) { fixture.content() }
        }
    private var frame = 0L
    private var generation = UUID.randomUUID().toString()
    private var last: JsonArray? = null

    fun close() = scene.close()

    fun busy() = scene.hasInvalidations()

    fun draw() {
        scene.render(System.nanoTime()).close()
        frame++
    }

    private fun capture(png: Boolean = false): Capture {
        val image = scene.render(System.nanoTime())
        frame++
        try {
            if (!fixture.allowCapture()) throw Unreadable("sensitive")
            val tree = Tree(scene.semanticsOwners)
            if (last != tree.nodes) {
                last = tree.nodes
                generation = UUID.randomUUID().toString()
            }
            val encoded =
                if (png) {
                    val data = checkNotNull(image.encodeToData())
                    try {
                        Base64.getEncoder().encodeToString(data.bytes)
                    } finally {
                        data.close()
                    }
                } else null
            return Capture(frame, generation, tree, encoded)
        } finally {
            image.close()
        }
    }

    suspend fun process(request: JsonObject): JsonObject {
        return try {
            when (request.str("op")) {
                "apply" -> apply(request)
                "snapshot" -> capture(request.str("png") == "true").json()
                "query" -> {
                    val value =
                        fixture.queries[request.str("name")]?.invoke()
                            ?: return problem("unsupported")
                    require(value.toString().length <= 1024)
                    buildJsonObject {
                        put("value", value)
                        put("observedAt", System.currentTimeMillis())
                    }
                }
                else -> act(request)
            }
        } catch (e: Unreadable) {
            problem(e.code)
        } catch (_: IllegalArgumentException) {
            problem("invalid_arguments")
        }
    }

    private suspend fun apply(request: JsonObject): JsonObject {
        val module =
            try {
                if (request.str("update") == "true") parseUpdate(host)
                else Overdub.parse(Overdub.nothing(host.hostId), host)
            } catch (_: PatchError) {
                return problem("incompatible_revision")
            }
        draw()
        val before = restart
        val job =
            ui.async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    reloader.show(module)
                    true
                } catch (_: CrashedChange) {
                    false
                }
            }
        while (!job.isCompleted) {
            draw()
            yield()
        }
        val isShown = job.await()
        generation = UUID.randomUUID().toString()
        if (!isShown) return problem("crashed")
        return rendered(before != restart)
    }

    fun rendered(restarted: Boolean): JsonObject {
        draw()
        return buildJsonObject {
            put("frame", frame)
            put("restart", restarted)
        }
    }

    private suspend fun act(request: JsonObject): JsonObject {
        val before = capture()
        if (request.str("op") == "invoke") {
            val action = fixture.actions[request.str("name")] ?: return problem("unsupported")
            action(request["args"]?.jsonObject ?: buildJsonObject {})
        } else {
            val error = before.act(request)
            if (error != null) return problem(error)
        }
        generation = UUID.randomUUID().toString()
        val settle = request.str("settle") == "true"
        val deadline =
            System.nanoTime() + request.getValue("timeout").jsonPrimitive.long * 1_000_000L
        var quiet = 0
        do {
            yield()
            draw()
            quiet = if (busy()) 0 else quiet + 1
            if (settle && quiet < 2) delay(16)
        } while (settle && quiet < 2 && System.nanoTime() < deadline)
        val response =
            try {
                capture().json(before)
            } catch (e: Unreadable) {
                problem(e.code)
            }
        return buildJsonObject {
            response.forEach { (k, v) -> put(k, v) }
            put("dispatched", true)
            if (settle) put("settled", quiet >= 2)
        }
    }
}
