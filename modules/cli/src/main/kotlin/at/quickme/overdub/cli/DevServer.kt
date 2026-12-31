package at.quickme.overdub.cli

import at.quickme.overdub.BuildInventory
import at.quickme.overdub.PatchError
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
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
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
 * @param releaseOf which kept release has exactly this build
 * @param events also gets what became of every update in the apps
 * @param root the project whose compiler errors an app may show, or null
 * @param isPublic whether apps in other networks find it, with the help of the servers of iroh
 */
internal class DevServer(
    private val key: DevKey,
    private val isCurrent: (String) -> Boolean = { true },
    private val releaseOf: (String) -> String? = { null },
    private val isPublic: Boolean = true,
    private val wait: Long = WAIT,
    private val known: Map<String, Lazy<BuildInventory?>> = emptyMap(),
    private val phones: Phones? = null,
    private val events: Events? = null,
    private val apkFeed: File? = null,
    root: File? = null,
    private val log: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One cache per save. Only builds the owner knows can allocate a cache entry. */
    private inner class Published(
        val index: ByteArray,
        val archive: UniversalUpdate?,
        val revision: String?,
    ) {
        val files = archive?.files.orEmpty()
        private val linked = ConcurrentHashMap<String, ByteArray>()

        fun payload(id: String): ByteArray {
            val update = archive ?: return index
            if (id.isEmpty() || (id != update.reference && id !in known)) return index
            return linked.computeIfAbsent(id) {
                try {
                    if (id == update.reference) update.forBuild()
                    else known.getValue(id).value?.let { update.forBuild(it) } ?: NEEDS_BUILD
                } catch (e: PatchError) {
                    log("cannot link for $id: ${e.message}")
                    NEEDS_BUILD
                }
            }
        }
    }

    private val updates = MutableStateFlow(emptyMap<String, Published>())
    private val buildProgress = BuildProgress(root)

    fun beginBuild() = buildProgress.begin()

    fun buildLine(line: String) = buildProgress.line(line)

    private val greeted = HashSet<String>()

    /** The exact builds of all apps that asked, also of those that get nothing. */
    private val running = MutableStateFlow(emptySet<String>())

    /** When an update was ready that no app has shown yet, by build. */
    private val waiting = HashMap<String, Long>()

    /** The updates that apps got, by the first line of their question and the hash. */
    private val given = HashMap<Pair<String, Int>, String?>()

    /** Those of [given] that failed. The next question of the app does not mean they are shown. */
    private val failed = HashSet<Pair<String, Int>>()
    private var endpoint: Endpoint? = null

    /**
     * Keep discovery and the connection alive during the first comparison. A poll still returns
     * within the normal timeout, so the app does not have to reconnect.
     */
    private val serving = MutableStateFlow(true)

    val isReady: Boolean
        get() = serving.value

    fun ready() {
        serving.value = true
    }

    /**
     * Throws an [IOException] if the port is taken. Not the one of iroh: whoever names that needs
     * Java 21, and that would be every command.
     */
    fun start(preparing: Boolean = false) {
        serving.value = !preparing
        val options =
            EndpointOptions(
                preset = if (isPublic) presetN0() else presetMinimal(),
                bindAddr = "0.0.0.0:${key.port}",
                secretKey = key.secret,
                alpns =
                    listOfNotNull(
                        PROTOCOL.encodeToByteArray(),
                        phones?.let { "overdub/tools/1".encodeToByteArray() },
                    ),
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

    /** Waits until an app of one of these [builds] asks, and says which. */
    fun awaitApp(builds: Set<String>): String = runBlocking {
        running.mapNotNull { all -> all.firstOrNull { it in builds } }.first()
    }

    fun offer(build: String, update: ByteArray, revision: String? = null) {
        val archive = UniversalUpdate.of(update)
        val index = archive?.index ?: update
        synchronized(this) {
            // for example after a change in a comment
            if (index.contentEquals(updates.value[build]?.index)) return
            waiting[build] = System.nanoTime()
            // Together with the time, or an answer about the update before would count for this
            // one.
            updates.update { it + (build to Published(index, archive, revision)) }
        }
    }

    private suspend fun serve(app: Incoming) {
        try {
            val connection: Connection = app.accept().connect()
            val diagnostics = connection.alpn().decodeToString() == "overdub/tools/1"
            while (true) {
                val stream = connection.acceptBi()
                scope.launch { if (diagnostics) phones?.serve(stream) else answer(stream) }
            }
        } catch (_: IrohException) {
            // the app is gone, it connects again after its next start
        }
    }

    private suspend fun answer(stream: BiStream) {
        try {
            val question = stream.recv().readToEnd(LONGEST_QUESTION).decodeToString()
            val lines = question.split('\n', limit = 4)
            val build = lines.first()
            if (build.startsWith("apk/")) {
                sendApk(stream, build)
                return
            }
            val after = lines.getOrNull(1)?.toIntOrNull() ?: 0
            // An empty acknowledgement requests a tag but only knows the payload hash.
            val acknowledged =
                if (lines.getOrNull(2) == "tools/1") lines.getOrNull(3).orEmpty() else null
            val bytes =
                if (build == ERRORS) {
                    buildProgress.current.value.errors.encodeToByteArray()
                } else if (build == Outcome.QUESTION) {
                    Outcome.of(question)?.let(::told)
                    ByteArray(0)
                } else if ('/' in build) {
                    val current = updates.value[build.substringBefore('/')]
                    current?.files?.get(build.substringAfter('/')) ?: ByteArray(0)
                } else {
                    val family = build.substringBefore(':')
                    val id = build.substringAfter(':', "")
                    running.update { it + id.ifEmpty { family } }
                    val isUi = lines.getOrNull(2) == "ui/2"
                    // The controls show how the first build gets on. Anything else waits for it.
                    if (
                        !isReady &&
                            !isUi &&
                            withTimeoutOrNull(wait) { serving.first { it } } == null
                    )
                        ByteArray(0)
                    else {
                        if (isReady) seen(family, id, after)
                        if (isUi) uiReply(family, id, after, lines.getOrNull(3))
                        else next(family, id, after, acknowledged)
                    }
                }
            stream.send().run {
                writeAll(bytes)
                finish()
            }
        } catch (_: IrohException) {
            // as above
        }
    }

    /** The request selects a digest in one explicitly shared channel, never a path on disk. */
    private fun sharedFile(request: String): File? {
        val dir = apkFeed ?: return null
        val name = request.substringAfterLast('/')
        if (name != "latest" && !APK.matches(name)) return null
        if (request != "apk/${dir.parentFile?.name}/${dir.name}/$name") return null
        return dir.resolve(name).takeIf {
            it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath())
        }
    }

    private suspend fun sendApk(stream: BiStream, request: String) {
        val send = stream.send()
        try {
            sharedFile(request)?.inputStream()?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    send.writeAll(if (n == buffer.size) buffer else buffer.copyOf(n))
                }
            }
        } catch (e: IOException) {
            log("Cannot read the APK feed: ${e.message}")
        }
        send.finish()
    }

    @Synchronized
    private fun seen(build: String, id: String, after: Int) {
        if (greeted.add(build)) {
            val release = releaseOf(id.ifEmpty { build })
            log(
                if (isCurrent(build)) "an app is connected"
                else if (release != null)
                    "an app of the release $release is connected. Run " +
                        "`overdub dev --release $release` to see changes in it."
                else "an app of another build is connected. Start the newest one to see changes."
            )
        }
        // an app that has just started did not wait for what is already there
        if (after == 0) waiting.remove(build)
        // An older app only asks for the next update as soon as it has done with the last one.
        val current = updates.value[build]?.payload(id)
        if (
            current !== NEEDS_BUILD &&
                after == current?.contentHashCode() &&
                question(build, id) to after !in failed
        )
            shown(build)
    }

    private fun shown(build: String) {
        waiting.remove(build)?.let {
            val time = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - it)
            log("on the screen after $time ms")
        }
    }

    private fun question(build: String, id: String) = if (id.isEmpty()) build else "$build:$id"

    @Synchronized
    private fun give(build: String, id: String, update: ByteArray, revision: String?) {
        if (update !== NEEDS_BUILD)
            given[question(build, id) to update.contentHashCode()] = revision
    }

    /**
     * Anyone with the link can say something. Only what is about an update that they got counts.
     */
    @Synchronized
    private fun told(outcome: Outcome) {
        val update = outcome.build to outcome.update
        if (update !in given) return
        events?.add(outcome.event, outcome.details(given[update]))
        val family = outcome.build.substringBefore(':')
        val newest = updates.value[family]?.payload(outcome.build.substringAfter(':', ""))
        val isNewest = newest?.contentHashCode() == outcome.update
        if (outcome.isShown) {
            failed -= update
            if (isNewest) shown(family)
        } else {
            failed += update
            log(outcome.text)
        }
    }

    /** Status changes wake a long poll even when a failed build produced no new bytes. */
    private suspend fun uiReply(
        build: String,
        id: String,
        after: Int,
        previous: String?,
    ): ByteArray {
        withTimeoutOrNull(wait) {
            combine(updates, buildProgress.current) { all, state ->
                    state.token() != previous ||
                        all[build]?.payload(id)?.let { it.contentHashCode() != after } == true
                }
                .first { it }
        }
        val newest = updates.value[build]
        val current = newest?.payload(id)
        val bytes =
            when {
                current != null ->
                    current
                        .takeUnless { it.contentHashCode() == after }
                        ?.also { give(build, id, it, newest.revision) }
                isReady && build.startsWith("u") && !isCurrent(build) ->
                    NEEDS_BUILD.takeUnless { it.contentHashCode() == after }
                else -> null
            } ?: ByteArray(0)
        return buildProgress.header(bytes.size) + bytes
    }

    private suspend fun next(
        build: String,
        id: String,
        after: Int,
        acknowledged: String?,
    ): ByteArray {
        val current =
            withTimeoutOrNull(wait) {
                updates
                    .mapNotNull { it[build] }
                    .first {
                        // Incompatible revisions can produce identical refusal bytes.
                        it.payload(id).contentHashCode() != after ||
                            (!acknowledged.isNullOrEmpty() &&
                                it.revision != null &&
                                it.revision != acknowledged)
                    }
            }
        val bytes =
            current?.payload(id)?.also { give(build, id, it, current.revision) }
                ?: if (build.startsWith("u") && build !in updates.value && !isCurrent(build))
                    NEEDS_BUILD
                else return ByteArray(0)
        return if (acknowledged == null) bytes
        else "revision ${current?.revision ?: "-"}\n".encodeToByteArray() + bytes
    }

    companion object {
        /** Both sides have to speak the same version, see `Protocol.kt` in `overdub-dev`. */
        private val APK = Regex("[0-9a-f]{64}[.]apk")
        const val PROTOCOL = "overdub/dev/1"

        /** What is wrong with the code. An older host has no such file and answers nothing. */
        private const val ERRORS = "errors/1"

        /** Short, so that an app soon notices if nobody is there any more. */
        private val NEEDS_BUILD = "!requires-new-build".encodeToByteArray()
        private const val WAIT = 2_000L
        private const val GOODBYE = 1_000L
        private const val LONGEST_QUESTION = 1_000u
    }
}
