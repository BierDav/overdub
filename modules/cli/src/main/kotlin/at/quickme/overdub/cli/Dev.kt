package at.quickme.overdub.cli

import at.quickme.overdub.BuildInventory
import at.quickme.overdub.PatchError
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlin.concurrent.thread

internal class Dev : CliktCommand(name = "dev") {
    override fun help(context: Context) =
        "Hot reload: shows every saved change in the running app. The app needs OverdubDev around its UI."

    private val project by
        option(help = "folder of the Gradle project")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))
    private val targets by
        option(
                "--target",
                help = "such as desktop or iosSimulatorArm64; without it, all that you built",
            )
            .multiple()
    private val manifests by
        option("--manifest", help = "additional trusted build manifest, may be repeated")
            .path(mustExist = true, canBeDir = false)
            .multiple()
    private val apkFeed by
        option(
                "--apk-feed",
                help = "one published apk/<applicationId>/<channel> directory to share",
            )
            .path(mustExist = true, canBeFile = false)
    private val tools by
        option("--tools", help = "Enable the local agent CLI and opt-in app pairing").flag()
    private val verbose by option(help = "show everything that Gradle prints").flag()

    override fun run() {
        val root = project.toFile().canonicalFile
        val apps = installedApps(root).filter { targets.isEmpty() || it.target in targets }
        if (apps.isEmpty()) fail("found no app. Build and start it first, then run this command.")
        val key =
            DevKey.of(root)
                ?: fail(
                    "the app has no hot reload. Add overdub-dev to its debug build, then build and " +
                        "start it again."
                )
        val agents = if (tools) AgentHost(root, key.public, apps) else null
        val server = serverFor(root, key, apps, agents)
        echo("overdub://dev/${key.public}")
        fun publishUpdates() {
            apps.forEach { app -> app.poll()?.let { show(app, it, server, agents) } }
        }
        // Associate any previous output with attempt zero before Gradle can write a new one.
        if (agents != null) {
            publishUpdates()
            agents.revisions.begin()
        }
        echo("waiting for changes of ${apps.joinToString { it.name }}")
        val gradle = continuousBuild(root, apps)
        val log = GradleLog(verbose) { echo(it) }
        thread(isDaemon = true) {
            gradle.inputStream.bufferedReader().forEachLine {
                agents?.revisions?.line(it)
                log.line(it)
            }
        }
        while (gradle.isAlive) {
            publishUpdates()
            Thread.sleep(POLL)
        }
        throw PrintMessage("Gradle has stopped", gradle.exitValue(), true)
    }

    private fun serverFor(
        root: File,
        key: DevKey,
        apps: List<InstalledApp>,
        agents: AgentHost?,
    ): DevServer {
        if (Runtime.version().feature() < JAVA)
            fail("hot reload needs Java $JAVA or newer, this is ${Runtime.version()}")
        val isCurrent = { build: String -> apps.any { it.build == build } }
        val known =
            (keptApps(root).map { it.manifest } + manifests.map { it.toFile() }).associate { file ->
                val id = file.manifestTarget()?.first ?: fail("invalid manifest: $file")
                id to
                    lazy {
                        try {
                            BuildInventory.fromManifest(file.readLines()).takeIf { it.build == id }
                        } catch (_: IOException) {
                            null
                        }
                    }
            }
        val server =
            DevServer(
                key,
                isCurrent,
                known = known,
                phones = agents?.phones,
                apkFeed = apkFeed?.toFile()?.canonicalFile,
            ) {
                echo(it)
            }
        try {
            server.start()
            Cables(key.port).start()
            agents?.start()
        } catch (e: IOException) {
            fail(
                "cannot use port ${key.port}. Does `overdub dev` already run for this project? " +
                    "It can show all targets at once. (${e.message})"
            )
        }
        Runtime.getRuntime()
            .addShutdownHook(
                thread(start = false) {
                    agents?.close()
                    server.stop()
                }
            )
        Adb.find(root)?.let { adb -> Adb(adb, key.port) { echo(it) }.start() }
        return server
    }

    private fun fail(message: String): Nothing = throw PrintMessage(message, 1, true)

    private fun show(app: InstalledApp, bytes: ByteArray, server: DevServer, agents: AgentHost?) {
        val update =
            try {
                UpdateFile.parse(bytes)
            } catch (_: PatchError) {
                return // Gradle is still writing, the next look finds the whole file
            }
        app.shown()
        // left over from before the last normal build
        if (!app.matches(update)) return
        val names =
            (update.universal?.link() ?: update.module).let { m ->
                m.entries.filterIndexed { i, _ -> i % 2 == 1 }.map { m.fns[it].name }
            }
        val revision = agents?.revisions?.publish(app, update, bytes, names)
        server.offer(update.build, bytes, revision)
        val text =
            if (names.isEmpty()) "like the installed app"
            else
                names.joinToString(limit = NAMES) {
                    it.substringBefore('(').substringAfterLast('/')
                }
        echo("${app.name}: $text")
    }

    private fun continuousBuild(root: File, apps: List<InstalledApp>): Process =
        // its input stays open, because Gradle stops when it ends
        startGradle(
            root,
            listOf("--continuous", "--console=plain", "-Poverdub.mode=dev") +
                "-Dorg.gradle.continuous.quietperiod=$QUIET" +
                apps.map { it.task },
        )

    private companion object {
        /** What the library of iroh is compiled for. */
        const val JAVA = 21
        const val POLL = 10L

        /**
         * Milliseconds that Gradle waits for more changes. Its own 250 are felt with every save.
         */
        const val QUIET = 30
        const val NAMES = 5
    }
}

/** A target of a module that was built, so an app of it may be running. */
internal class InstalledApp(root: File, private val module: File, val target: String) {
    private val manifest = File(module, "build/overdub/installed/$target.manifest")

    val sceneFile = File(manifest.parentFile, "$target.scene")
    val host: String?
        get() = header()?.first

    val build: String?
        get() = header()?.second

    fun matches(update: UpdateFile) =
        header() == ((update.universal?.reference ?: update.build) to update.build)

    /** Exact reference for stale output checks, family for requests from devices. */
    private fun header(): Pair<String, String>? =
        try {
            manifest.manifestTarget()
        } catch (_: IOException) {
            null
        }

    private val path = pathOf(module, root)
    val name = listOf(path, target).filter { it.isNotEmpty() }.joinToString(" ")
    val task = taskOf(path, "overdubUpdate" + target.replaceFirstChar(Char::uppercase))
    private val update = File(module, "build/overdub/dev/$target/update.ovd")
    private var last = 0L to 0L

    private fun state() = update.lastModified() to update.length()

    /** The update if it is another one than at the last [shown]. */
    fun poll(): ByteArray? =
        if (state() == last || !update.exists()) null
        else
            try {
                update.readBytes()
            } catch (_: IOException) {
                null // Gradle has just deleted it for the next one
            }

    fun shown() {
        last = state()
    }
}

internal fun installedApps(root: File): List<InstalledApp> =
    manifestsIn(root)
        .filter { it.parentFile.endsWith("build/overdub/installed") }
        .map {
            InstalledApp(
                root,
                it.parentFile.parentFile.parentFile.parentFile,
                it.name.removeSuffix(".manifest"),
            )
        }
        .toList()
