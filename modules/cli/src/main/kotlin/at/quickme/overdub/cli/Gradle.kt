package at.quickme.overdub.cli

import at.quickme.overdub.BuildInventory
import com.github.ajalt.clikt.core.PrintMessage
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

internal val windows = System.getProperty("os.name").startsWith("Windows")

/**
 * Starts the wrapper of the project, or the Gradle of this computer. It ends with this command. A
 * build inside of another one seldom has a wrapper of its own.
 */
internal fun startGradle(root: File, arguments: List<String>): Process {
    val name = if (windows) "gradlew.bat" else "gradlew"
    val repository = generateSequence(root) { it.parentFile }.find { File(it, ".git").exists() }
    val wrapper =
        generateSequence(root) { folder -> folder.parentFile.takeIf { folder != repository } }
            .takeWhile { it == root || repository != null }
            .map { File(it, name) }
            .find { it.exists() }
    val command = wrapper?.path ?: "gradle"
    val gradle =
        try {
            ProcessBuilder(listOf(command) + arguments)
                .directory(root)
                .redirectErrorStream(true)
                .start()
        } catch (e: IOException) {
            throw PrintMessage("cannot start Gradle: ${e.message}", 1, true)
        }
    Runtime.getRuntime().addShutdownHook(thread(start = false) { gradle.endGradle() })
    return gradle
}

/**
 * On Windows this process is only the batch file, and Gradle's client is its child. The daemon is
 * one level lower and stays. Elsewhere the client replaces the script, and a daemon can be its
 * child.
 */
internal fun Process.endGradle() {
    if (windows) children().forEach { it.destroy() }
    destroy()
}

/** The same for one that another `overdub dev` has started. */
internal fun ProcessHandle.endGradle() {
    if (windows) children().forEach { it.destroy() }
    destroy()
}

/** What Gradle calls a [module], empty for the project itself. */
internal fun pathOf(module: File, root: File) =
    module.relativeTo(root).invariantSeparatorsPath.replace('/', ':')

internal fun taskOf(path: String, name: String) = (if (path.isEmpty()) ":" else ":$path:") + name

/** The manifests of apps in the store, those that were kept and those in the build folders. */
internal fun manifestsIn(root: File): Sequence<File> =
    root
        .walkTopDown()
        .onEnter {
            it == root || !it.name.startsWith(".") && it.name !in setOf("node_modules", "src")
        }
        .maxDepth(MODULE_DEPTH)
        .filter { it.name.endsWith(".manifest") && !isPart(it) }

/** Other modules have a manifest, too. It starts with the ID, the versions and their name. */
private fun isPart(manifest: File) = manifest.useLines { lines ->
    lines.take(HEAD).any { it.startsWith("@\t") }
}

internal fun File.manifestTarget() = useLines { BuildInventory.targetOf(it.take(2).toList()) }

private const val MODULE_DEPTH = 8
private const val HEAD = 3

/**
 * Leaves only what is wrong with the code.
 *
 * @param reasons also says why Gradle failed if the code was not the reason. Without it, the caller
 *   does.
 */
internal class GradleLog(
    private val verbose: Boolean,
    private val reasons: Boolean = false,
    private val out: (String) -> Unit,
) {
    private var inError = false
    private var inReason = false
    private var codeIsWrong = false

    fun line(line: String) {
        if (line.startsWith("e: ")) {
            inError = true
            codeIsWrong = true
        } else if (line.isBlank() || line.startsWith("> Task") || line.startsWith("FAILURE"))
            inError = false
        if (line.startsWith("* ")) inReason = line == "* What went wrong:"
        else if (line.startsWith("BUILD ")) {
            inReason = false
            codeIsWrong = false
        }
        val isReason = reasons && inReason && !codeIsWrong
        if (verbose || inError || isReason && line.isNotBlank() && !line.startsWith("* ")) out(line)
    }
}
