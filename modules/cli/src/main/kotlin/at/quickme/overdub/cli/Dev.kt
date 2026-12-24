package at.quickme.overdub.cli

import at.quickme.overdub.PatchError
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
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
    private val port by option(help = "port for the apps").int().default(PORT)
    private val lan by
        option(help = "also for phones in the network, not only this computer").flag()
    private val verbose by option(help = "show everything that Gradle prints").flag()

    override fun run() {
        val root = project.toFile().canonicalFile
        val apps = installedApps(root).filter { targets.isEmpty() || it.target in targets }
        if (apps.isEmpty())
            throw PrintMessage(
                "found no app. Build and start it first, then run this command.",
                1,
                true,
            )
        val server = DevServer(port, lan) { echo(it) }
        server.start()
        echo("waiting for changes of ${apps.joinToString { it.name }}, apps ask port $port")
        val gradle = continuousBuild(root, apps)
        Runtime.getRuntime().addShutdownHook(thread(start = false) { gradle.destroy() })
        val log = GradleLog(verbose) { echo(it) }
        thread(isDaemon = true) { gradle.inputStream.bufferedReader().forEachLine(log::line) }
        while (gradle.isAlive) {
            apps.forEach { app -> app.poll()?.let { show(app, it, server) } }
            Thread.sleep(POLL)
        }
        throw PrintMessage("Gradle has stopped", gradle.exitValue(), true)
    }

    private fun show(app: InstalledApp, bytes: ByteArray, server: DevServer) {
        val update =
            try {
                UpdateFile.parse(bytes)
            } catch (_: PatchError) {
                return // Gradle is still writing, the next look finds the whole file
            }
        app.shown()
        server.offer(update.build, bytes)
        val names =
            update.module.let { m ->
                m.entries.filterIndexed { i, _ -> i % 2 == 1 }.map { m.fns[it].name }
            }
        val text =
            if (names.isEmpty()) "like the installed app"
            else
                names.joinToString(limit = NAMES) {
                    it.substringBefore('(').substringAfterLast('/')
                }
        echo("${app.name}: $text")
    }

    private fun continuousBuild(root: File, apps: List<InstalledApp>): Process {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val wrapper = File(root, if (windows) "gradlew.bat" else "gradlew")
        val command = if (wrapper.exists()) wrapper.path else "gradle"
        // its input stays open, because Gradle stops when it ends
        return try {
            ProcessBuilder(
                    listOf(command, "--continuous", "--console=plain", "-Poverdub.mode=dev") +
                        "-Dorg.gradle.continuous.quietperiod=$QUIET" +
                        apps.map { it.task }
                )
                .directory(root)
                .redirectErrorStream(true)
                .start()
        } catch (e: IOException) {
            throw PrintMessage("cannot start Gradle: ${e.message}", 1, true)
        }
    }

    private companion object {
        const val PORT = 4280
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
    private val path = module.relativeTo(root).invariantSeparatorsPath.replace('/', ':')
    val name = listOf(path, target).filter { it.isNotEmpty() }.joinToString(" ")
    val task =
        (if (path.isEmpty()) ":" else ":$path:") +
            "overdubUpdate" +
            target.replaceFirstChar(Char::uppercase)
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
    root
        .walkTopDown()
        .onEnter {
            it == root || !it.name.startsWith(".") && it.name !in setOf("node_modules", "src")
        }
        .maxDepth(MODULE_DEPTH)
        .filter {
            it.name.endsWith(".manifest") && it.parentFile.endsWith("build/overdub/installed")
        }
        .map {
            InstalledApp(
                root,
                it.parentFile.parentFile.parentFile.parentFile,
                it.name.removeSuffix(".manifest"),
            )
        }
        .toList()

private const val MODULE_DEPTH = 8

/** Leaves only what is wrong with the code. */
internal class GradleLog(private val verbose: Boolean, private val out: (String) -> Unit) {
    private var inError = false

    fun line(line: String) {
        if (line.startsWith("e: ")) inError = true
        else if (line.isBlank() || line.startsWith("> Task") || line.startsWith("FAILURE"))
            inError = false
        if (verbose || inError) out(line)
    }
}
