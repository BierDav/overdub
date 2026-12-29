package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.nio.file.Path

/** From a checkout to a link, with what the app says in `overdubApk`. See docs/tracks.md. */
internal class Share : CliktCommand(name = "share") {
    override fun help(context: Context) =
        "Prints a link that opens this checkout in the installed app: builds it and uploads it, or shows every saved change with --live."

    private val live by
        option(
                "--live",
                help = "no build: shows every saved change in the app, as long as this runs",
            )
            .flag()
    private val title by
        option(help = "what changes, for people; by default that of the pull request or commit")
    private val branch by option(help = "by default the one that is checked out")
    private val module by
        option(help = "Gradle path such as :androidApp, if several apps have tracks")
    private val project by
        option(help = "folder of the Gradle project")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))
    private val verbose by option(help = "show everything that Gradle prints").flag()

    override fun run() {
        val folder = project.toFile().canonicalFile
        // Gradle starts there as well when somebody calls it in a module.
        val root = generateSequence(folder) { it.parentFile }.find(::isBuild) ?: folder
        if (live) {
            if (title != null || branch != null)
                throw UsageError("--live has the name of the checkout, not --title or --branch")
            preview(root)
        } else upload(root)
    }

    private fun upload(root: File) {
        val checkout = Checkout(root)
        // before the build, which takes longer
        val name = branch ?: checkout.branch()
        echo("builds the app", err = true)
        val app = ask(root, "build")
        val apk = app.apk ?: fail("Gradle has not said where the APK is")
        val pull = checkout.pull(name)
        val title = title ?: pull?.title ?: checkout.subject
        val shop = DeploymentServer(app.server)
        val link = send(shop, checkout.change(name, title), apk.toPath())
        echo(link)
        // The job of the pull request does the same, but only at the next push.
        if (pull != null)
            shop.track(
                "pull",
                listOf("branch" to name, "number" to "${pull.number}", "title" to title),
            )
    }

    private fun preview(root: File) {
        val server = ask(root, "live").server
        fetchReleases(root, DeploymentServer(server))
        val modules = keptApps(root).map { it.module } + installedApps(root).map { it.module }
        // A part of the app can be a build of its own, which starts sooner than all of it.
        val build = modules.map { buildOf(it, root) }.distinct().singleOrNull() ?: root
        val arguments = listOf("--project", build.path, "--link", server)
        Dev(isShared = true).parse(if (verbose) arguments + "--verbose" else arguments)
    }

    /** The phone has one of the last releases of Main, or a build of this computer. */
    private fun fetchReleases(root: File, server: DeploymentServer) {
        val known = keptApps(root).mapTo(HashSet()) { it.release }
        for (name in server.releases()) if (name !in known) {
            echo("gets the files of $name", err = true)
            ReleaseFiles(root).unpack(name, server.release(name))
        }
    }

    private fun buildOf(module: File, root: File): File =
        generateSequence(module) { it.parentFile }.takeWhile { it != root }.firstOrNull(::isBuild)
            ?: root

    private fun isBuild(folder: File) =
        listOf("settings.gradle.kts", "settings.gradle").any { File(folder, it).isFile }

    private class SharedApp(val server: String, val apk: File?)

    /** Gradle knows the settings of the app, and builds it if the [mode] needs that. */
    private fun ask(root: File, mode: String): SharedApp {
        val answers = File(root, "build/overdub/share")
        answers.deleteRecursively()
        val task = listOfNotNull(module?.trimEnd(':'), TASK).joinToString(":")
        val gradle = startGradle(root, listOf(task, "-Poverdub.share=$mode", "--console=plain"))
        gradle.outputStream.close()
        val log = GradleLog(verbose, reasons = true) { echo(it, err = true) }
        var isMissing = false
        gradle.inputStream.bufferedReader().forEachLine {
            if ("ask '$TASK' not found" in it || "ask with path '$task' not found" in it)
                isMissing = true
            log.line(it)
        }
        if (gradle.waitFor() != 0)
            fail(
                if (isMissing)
                    "no Android app in $root has the plugin at.quickme.overdub.apk of this version, see docs/tracks.md"
                else if (verbose) "the build has failed"
                else "the build has failed. --verbose shows all of it"
            )
        val apps = answers.listFiles().orEmpty()
        val answer =
            apps.singleOrNull()?.readLines()
                ?: fail("several apps have tracks. Pass --module with one of them")
        return SharedApp(answer.first(), answer.getOrNull(1)?.let(::File))
    }

    private fun fail(message: String): Nothing = throw PrintMessage(message, 1, true)

    private companion object {
        const val TASK = "overdubShare"
    }
}
