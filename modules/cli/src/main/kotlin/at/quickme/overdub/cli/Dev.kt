package at.quickme.overdub.cli

import at.quickme.overdub.BuildInventory
import at.quickme.overdub.PatchError
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.Properties
import java.util.UUID
import kotlin.concurrent.thread

/** @param isShared for `overdub share --live`, which has looked for all builds that may run */
internal class Dev(private val isShared: Boolean = false) : CliktCommand(name = "dev") {
    override fun help(context: Context) =
        "Hot reload: shows every saved change in the running app. Wrap the development UI in OverdubDevFrame or OverdubDev."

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
    private val release by
        option(
            "--release",
            help =
                "compare with this kept release, such as 1.4.0, and not with the last build here; without a build, the running app decides",
        )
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
    private val link by
        option(
            "--link",
            help =
                "address of the app on the deployment server: also prints a link that opens this checkout in the installed app",
        )
    private val tools by
        option("--tools", help = "Enable the local agent CLI and opt-in app pairing").flag()
    private val verbose by option(help = "show everything that Gradle prints").flag()

    /** What changes are compiled for. Until the running app has said its build, all that fit. */
    @Volatile private var apps = emptyList<InstalledApp>()

    override fun run() {
        if (Runtime.version().feature() < JAVA)
            fail("hot reload needs Java $JAVA or newer, this is ${Runtime.version()}")
        val root = project.toFile().canonicalFile
        val candidates = candidatesIn(root)
        if (candidates.isEmpty())
            fail(
                if (isShared)
                    "the server has no files of Main to compare the code with. Publish Main with " +
                        "`overdub publish-apk --release`, or run `overdub share` without --live."
                else
                    "found no app. Build and start it first, or keep the files of the release that " +
                        "runs in the folder `overdub`. Then run this command."
            )
        val fromRelease = candidates.any { it.release != null }
        val key =
            DevKey.of(root)
                ?: if (fromRelease || link != null) DevKey.create(root)
                else
                    fail(
                        "the app has no hot reload. Add overdub-dev-ui or overdub-dev to its debug build, then build " +
                            "and start it again."
                    )
        val agents = if (tools) AgentHost(root, key.public, candidates) else null
        apps = candidates
        val prepare = agents == null && !isShared && candidates.all { it.localJvm }
        val server = serverFor(root, key, agents, prepare)
        // The port is ours, so no other session of this checkout is alive.
        if (Leftover(root).end()) echo("ended the Gradle of an earlier overdub dev")
        echo("overdub://dev/${key.public}")
        link?.let {
            val dev = Computer.link(key.public, Checkout(root).name)
            echo("${it.trimEnd('/')}/dev#$dev")
            echo("this computer is ${dev.fingerprint}")
        }
        if (!isClear(candidates)) apps = running(candidates, server)
        fun publishUpdates() {
            apps.forEach { app -> app.poll()?.let { show(app, it, server, agents) } }
        }
        // Associate any previous output with attempt zero before Gradle can write a new one.
        if (agents != null) {
            publishUpdates()
            agents.revisions.begin()
        }
        val names = apps.joinToString { it.name }
        val waiting = "waiting for changes of $names"
        if (prepare) echo("preparing the first update for $names") else echo(waiting)
        if (isShared) echo("changes elsewhere need a build: overdub share")
        watch(root, prepare, server, agents, waiting, ::publishUpdates)
    }

    private fun watch(
        root: File,
        prepare: Boolean,
        server: DevServer,
        agents: AgentHost?,
        waiting: String,
        publishUpdates: () -> Unit,
    ): Nothing {
        val retry = if (apps.all { it.localJvm }) KotlinRetry() else null
        val resets = mutableMapOf<String, String>()
        val log =
            GradleLog(verbose, reasons = true) {
                echo(it)
                if (isShared && NEEDS_BUILD in it)
                    echo("This cannot be shown live. Build it: overdub share")
            }
        while (true) {
            server.beginBuild()
            val gradle = continuousBuild(root, apps, prepare, resets.values)
            Leftover(root).record(gradle.toHandle())
            var failed: String? = null
            val reader =
                thread(isDaemon = true) {
                    gradle.inputStream.bufferedReader().use { input ->
                        while (true) {
                            val line = input.readLine() ?: break
                            agents?.revisions?.line(line)
                            log.line(line)
                            failed = retry?.line(line)
                            if (failed != null) break
                            if (!server.isReady) server.firstBuild(line) { echo(waiting) }
                            // After both: a build that is tried again hasn't failed, and an app
                            // that
                            // hears of the end of the first one gets its answer with it.
                            server.buildLine(line)
                        }
                    }
                    if (failed != null) gradle.endGradle()
                }
            while (gradle.isAlive) {
                if (server.isReady) publishUpdates()
                Thread.sleep(POLL)
            }
            reader.join()
            val task = failed ?: throw PrintMessage("Gradle has stopped", gradle.exitValue(), true)
            echo("retrying $task with a full Kotlin compilation")
            resets[task] = "-Poverdub.retry.$task=${UUID.randomUUID()}"
            agents?.revisions?.begin()
        }
    }

    /**
     * What the changes can be compared with: the last build on this computer, or else the kept
     * releases. Nobody has to build an app again that runs already.
     */
    private fun candidatesIn(root: File): List<InstalledApp> {
        fun List<InstalledApp>.wanted() = filter { targets.isEmpty() || it.target in targets }
        val built = installedApps(root)
        if (release == null && !isShared)
            built
                .wanted()
                .ifEmpty { null }
                ?.let {
                    return it
                }
        val kept = keptApps(root)
        val known = kept.map { it.release }.distinct()
        if (release != null && release !in known)
            throw UsageError(
                "there is no release $release, " +
                    if (known.isEmpty()) "none is kept in $root" else "only ${known.joinToString()}"
            )
        return kept
            .filter { release == null || it.release == release }
            .map { InstalledApp(root, it.module, it.target, it.release) }
            .plus(if (isShared) built else emptyList())
            .wanted()
    }

    /** Whether nothing is left to ask the running app. Gradle compiles for one app at a time. */
    private fun isClear(candidates: List<InstalledApp>) =
        candidates.size == 1 ||
            candidates.all { it.release == null } ||
            release != null && targets.isNotEmpty() && candidates.distinctBy { it.path }.size == 1

    /** Compiles only for the app that runs, not for every target and release that was kept. */
    private fun running(candidates: List<InstalledApp>, server: DevServer): List<InstalledApp> {
        echo(
            "waiting for the app, to see which build it is: " +
                candidates.joinToString(limit = NAMES) { it.name }
        )
        val build = server.awaitApp(candidates.mapNotNullTo(HashSet()) { it.host })
        return listOf(candidates.last { it.host == build })
    }

    private fun serverFor(
        root: File,
        key: DevKey,
        agents: AgentHost?,
        prepare: Boolean,
    ): DevServer {
        val isCurrent = { build: String -> apps.any { it.build == build } }
        val kept = keptApps(root)
        val releases = kept.associate { it.manifest.manifestTarget()?.first to it.release }
        val known =
            (kept.map { it.manifest } + manifests.map { it.toFile() }).associate { file ->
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
                releaseOf = { build -> releases[build] },
                known = known,
                phones = agents?.phones,
                events = agents?.revisions?.events,
                apkFeed = apkFeed?.toFile()?.canonicalFile,
                // Whoever has a link to try the app need not see its source.
                root = root.takeIf { !isShared },
            ) {
                echo(it)
            }
        try {
            server.start(preparing = prepare)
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
        server.offer(update.build, bytes, revision, app.later())
        val text =
            if (names.isEmpty()) "like the installed app"
            else
                names.joinToString(limit = NAMES) {
                    it.substringBefore('(').substringAfterLast('/')
                }
        echo("${app.name}: $text")
    }

    private fun continuousBuild(
        root: File,
        apps: List<InstalledApp>,
        prepare: Boolean,
        resets: Collection<String>,
    ): Process {
        val release = apps.firstNotNullOfOrNull { it.release }
        // Another app can have a release of the same name, with other data of a shared module.
        val app = apps.map { it.path }.distinct().singleOrNull()
        return startGradle(
            root,
            listOf("--continuous", "--console=plain", "-Poverdub.mode=dev") +
                "-Dorg.gradle.continuous.quietperiod=$QUIET" +
                listOfNotNull(
                    commonSourcesOption(root, apps),
                    // Readiness needs the first build result even in projects that use quiet
                    // logging.
                    "-Dorg.gradle.logging.level=lifecycle".takeIf { prepare },
                    "-Poverdub.share=live".takeIf { isShared },
                    release?.let { "-Poverdub.dev.release=$it" },
                    app?.takeIf { release != null }?.let { "-Poverdub.app=:$it" },
                ) +
                resets +
                apps.map { it.task },
        )
    }

    private companion object {
        /** What the library of iroh is compiled for. */
        const val JAVA = 21
        const val POLL = 10L
        /** Part of every message that asks for a build of the app. */
        const val NEEDS_BUILD = "store build"

        /**
         * Milliseconds that Gradle waits for more changes. Its own 250 are felt with every save.
         */
        const val QUIET = 30
        const val NAMES = 5
    }
}

/**
 * A target of a module that was built, so an app of it may be running.
 *
 * @property release null for the last build on this computer
 */
internal class InstalledApp(
    root: File,
    val module: File,
    val target: String,
    val release: String? = null,
) {
    private val manifest =
        File(
            module,
            "${release?.let { "overdub/$it" } ?: "build/overdub/installed"}/$target.manifest",
        )

    /** The normal build leaves its JVM classes here while updates use their own folder. */
    val localJvm
        get() =
            release == null &&
                File(module, "build/classes/kotlin/$target/main").walkTopDown().any {
                    it.isFile && it.extension == "class"
                }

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

    val path = pathOf(module, root)
    val name = listOfNotNull(path, target, release).filter { it.isNotEmpty() }.joinToString(" ")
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

    /** What this update cannot show. The compiler writes it before the update. */
    fun later(): Later =
        try {
            Later.of(File(update.parentFile, "report.txt").readText())
        } catch (_: IOException) {
            Later.NOTHING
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

/** Gradle can reuse the previous update unchanged when the user repairs a failed first build. */
internal fun DevServer.firstBuild(line: String, waiting: () -> Unit) {
    if (line.startsWith("BUILD SUCCESSFUL")) ready()
    else if (!line.startsWith("BUILD FAILED")) return
    waiting()
}

internal fun commonSourcesOption(root: File, apps: List<InstalledApp>): String? {
    if (!apps.all { it.localJvm }) return null
    val key = "kotlin.jvm.enableIncrementalCompilationOfCommonSources"
    val home =
        System.getenv("GRADLE_USER_HOME")?.let(::File)
            ?: File(System.getProperty("user.home"), ".gradle")
    val properties = Properties()
    for (folder in listOf(root, home)) {
        val file = File(folder, "gradle.properties")
        if (file.isFile) file.inputStream().use { properties.load(it) }
    }
    fun setting(name: String) =
        properties.getProperty(name) ?: System.getenv("ORG_GRADLE_PROJECT_$name")
    if (
        setting(key) != null ||
            setting("overdub.incremental") == "false" ||
            setting("overdub.full").toBoolean()
    )
        return null
    return "-P$key=true"
}

/** Kotlin can reject a correct common declaration after an incremental JVM compile. */
internal class KotlinRetry {
    private var suspect = false
    private var task: String? = null
    private var retried = false

    fun line(line: String): String? {
        if (line.startsWith("Execution failed for task '")) {
            task =
                line.substringAfter('\'').substringBefore('\'').takeIf {
                    it.substringAfterLast(':').startsWith("compileKotlin")
                }
        }
        if (
            "EXPECT_ACTUAL_IR_MISMATCH" in line ||
                "doesn't match the 'actual' declaration" in line ||
                "Unhandled intrinsic in ExpressionCodegen" in line ||
                "Incremental compilation failed" in line
        )
            suspect = true
        if (!line.startsWith("BUILD ")) return null
        val retry = task.takeIf { suspect && !retried && line.startsWith("BUILD FAILED") }
        retried = retry != null
        suspect = false
        task = null
        return retry
    }
}
