package at.quickme.overdub.cli

import at.quickme.overdub.UniversalUpdate
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.Incoming
import computer.iroh.IrohException
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import computer.iroh.presetN0
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hands updates to running apps, over iroh. An app asks with its build and the hash of the last
 * update, and gets an answer as soon as there is another one, or an empty one after a while.
 *
 * @param isCurrent whether an app of this build gets the updates, or is an older one
 * @param isPublic whether apps in other networks find it, with the help of the servers of iroh
 */
internal class DevServer(
    private val key: DevKey,
    private val isCurrent: (String) -> Boolean = { true },
    private val isPublic: Boolean = true,
    private val wait: Long = WAIT,
    private val log: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Published(val index: ByteArray, val files: Map<String, ByteArray>)

    private val updates = MutableStateFlow(emptyMap<String, Published>())
    private val greeted = HashSet<String>()

    /** When an update was ready that no app has shown yet, by build. */
    private val waiting = HashMap<String, Long>()
    private var endpoint: Endpoint? = null

    /**
     * Throws an [IOException] if the port is taken. Not the one of iroh: whoever names that needs
     * Java 21, and that would be every command.
     */
    fun start() {
        val options =
            EndpointOptions(
                preset = if (isPublic) presetN0() else presetMinimal(),
                bindAddr = "0.0.0.0:${key.port}",
                secretKey = key.secret,
                alpns = listOf(PROTOCOL.encodeToByteArray()),
                relayMode = if (isPublic) null else RelayMode.disabled(),
            )
        val endpoint =
            try {
                runBlocking { Endpoint.bind(options) }
            } catch (e: IrohException) {
                throw IOException(e.message(), e)
            }
        this.endpoint = endpoint
        scope.launch {
            while (true) {
                val app = endpoint.acceptNext() ?: break
                launch { serve(app) }
            }
        }
    }

    /** Tells the apps, so that they do not have to find out. */
    fun stop() {
        scope.cancel()
        runBlocking { withTimeoutOrNull(GOODBYE) { endpoint?.shutdown() } }
    }

    fun offer(build: String, update: ByteArray) {
        val archive = UniversalUpdate.of(update)
        val index = archive?.index ?: update
        synchronized(this) {
            // for example after a change in a comment
            if (index.contentEquals(updates.value[build]?.index)) return
            waiting[build] = System.nanoTime()
        }
        updates.update { it + (build to Published(index, archive?.files.orEmpty())) }
    }

    private suspend fun serve(app: Incoming) {
        try {
            val connection: Connection = app.accept().connect()
            while (true) {
                val stream = connection.acceptBi()
                scope.launch { answer(stream) }
            }
        } catch (_: IrohException) {
            // the app is gone, it connects again after its next start
        }
    }

    private suspend fun answer(stream: BiStream) {
        try {
            val question = stream.recv().readToEnd(LONGEST_QUESTION).decodeToString()
            val build = question.substringBefore('\n')
            val after = question.substringAfter('\n').toIntOrNull() ?: 0
            val bytes =
                if ('/' in build) {
                    val current = updates.value[build.substringBefore('/')]
                    current?.files?.get(build.substringAfter('/')) ?: ByteArray(0)
                } else {
                    seen(build, after)
                    next(build, after)
                }
            stream.send().run {
                writeAll(bytes)
                finish()
            }
        } catch (_: IrohException) {
            // as above
        }
    }

    @Synchronized
    private fun seen(build: String, after: Int) {
        val updates = updates.value
        if (greeted.add(build))
            log(
                if (isCurrent(build)) "an app is connected"
                else "an app of another build is connected. Start the newest one to see changes."
            )
        // an app that has just started did not wait for what is already there
        if (after == 0) waiting.remove(build)
        // an app asks for the next update as soon as it shows the last one
        if (after == updates[build]?.index?.contentHashCode())
            waiting.remove(build)?.let {
                val time = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - it)
                log("on the screen after $time ms")
            }
    }

    private suspend fun next(build: String, after: Int): ByteArray =
        withTimeoutOrNull(wait) {
            updates.mapNotNull { it[build]?.index }.first { it.contentHashCode() != after }
        }
            ?: if (build.startsWith("u") && build !in updates.value && !isCurrent(build))
                "!requires-new-build".encodeToByteArray()
            else ByteArray(0)

    companion object {
        /** Both sides have to speak the same version, see `Protocol.kt` in `overdub-dev`. */
        const val PROTOCOL = "overdub/dev/1"

        /** Short, so that an app soon notices if nobody is there any more. */
        private const val WAIT = 2_000L
        private const val GOODBYE = 1_000L
        private const val LONGEST_QUESTION = 1_000u
    }
}
