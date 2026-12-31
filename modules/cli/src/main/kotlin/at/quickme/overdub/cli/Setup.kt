package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

private const val PLUGIN = "at.quickme.overdub"
private const val PREFIX = "overdub-project "
private val cliVersion = resource("overdub-cli-version.txt").trim()
private val supportedKotlin =
    resource("overdub-compilers.txt").trim().lines().map { it.substringBefore('=') }

private fun resource(name: String) =
    checkNotNull(Doctor::class.java.getResource("/$name")).readText()

private fun stop(message: String): Nothing = throw PrintMessage(message, 1, true)

private data class Module(
    val path: String,
    val build: File,
    val kotlin: String,
    val targets: String,
    val unsupported: String?,
    val compose: String?,
    val version: String?,
    val release: String?,
) {
    fun description() =
        "$path Kotlin $kotlin ($targets)" +
            (compose?.let { ", Compose runtime $it" } ?: "") +
            (version?.let { ", Overdub $it" } ?: "") +
            (release?.let { ", release $it" } ?: "")

    fun checkSetup() {
        if (kotlin !in supportedKotlin)
            stop(
                "$path uses Kotlin $kotlin. Overdub supports Kotlin ${supportedKotlin.joinToString(" and ")}."
            )
        if (targets.isBlank())
            stop("$path has no Kotlin targets. Configure a target such as jvm().")
        if (!unsupported.isNullOrEmpty())
            stop(
                "$path has targets without an Overdub runtime ($unsupported). Choose a module with only JVM, Android, iOS arm64 or macOS arm64 targets."
            )
        if (version != null && version != cliVersion)
            stop(
                "$path uses Overdub $version. Use the CLI from the same release (this is $cliVersion)."
            )
    }
}

/** Ask Gradle for the applied plugins, including those from aliases and conventions. */
private fun inspectProject(root: File): List<Module> {
    if (listOf("settings.gradle.kts", "settings.gradle").none { root.resolve(it).isFile })
        stop(
            "No Gradle settings in $root. Use --project with the folder containing settings.gradle.kts."
        )
    val script = Files.createTempFile("overdub-project", ".gradle")
    val modules = mutableListOf<Module>()
    try {
        script.toFile().writeText(resource("overdub-project.gradle"))
        val gradle =
            startGradle(
                root,
                listOf(
                    "--init-script",
                    script.toString(),
                    "--console=plain",
                    "--no-configuration-cache",
                    "--no-configure-on-demand",
                    "--dry-run",
                    ":help",
                ),
            )
        gradle.outputStream.close()
        val messages = ArrayDeque<String>()
        gradle.inputStream.bufferedReader().forEachLine { line ->
            if (line.startsWith(PREFIX)) {
                val info = Json.parseToJsonElement(line.removePrefix(PREFIX)).jsonObject
                modules +=
                    Module(
                        checkNotNull(info.str("path")),
                        File(checkNotNull(info.str("build"))),
                        checkNotNull(info.str("kotlin")),
                        checkNotNull(info.str("targets")),
                        info.str("unsupported"),
                        info.str("compose"),
                        info.str("version"),
                        info.str("release"),
                    )
            } else {
                if (messages.size == 40) messages.removeFirst()
                messages.add(line)
            }
        }
        if (gradle.waitFor() != 0)
            stop(
                "Gradle could not configure $root. Check the plugin repositories and run ./gradlew help.\n" +
                    messages.joinToString("\n")
            )
    } finally {
        Files.deleteIfExists(script)
    }
    if (modules.isEmpty())
        stop("No Kotlin Multiplatform module in $root. Check --project and the Kotlin plugins.")
    return modules
}

internal class Doctor : CliktCommand(name = "doctor") {
    override fun help(context: Context) =
        "Ask Gradle to check the app module, targets and Overdub versions."

    private val project by
        option(help = "folder of the Gradle project")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))

    override fun run() {
        echo("Overdub CLI $cliVersion, Java ${Runtime.version()}")
        if (Runtime.version().feature() < 21) echo("Hot reload needs Java 21 or newer.")
        val modules = inspectProject(project.toFile().canonicalFile)
        for (m in modules) echo(m.description())
        for (m in modules) if (m.version != null) m.checkSetup()
        val apps = modules.filter { it.release != null }
        if (apps.isEmpty())
            stop(
                "No app declares a release. Run overdub init --release <version> in the Gradle project."
            )
        for (app in apps) {
            val kept = app.build.parentFile.resolve("overdub/${app.release}")
            if (kept.listFiles().orEmpty().none { it.extension == "manifest" && it.isFile })
                echo(
                    "No manifest for ${app.release} yet. Run overdub release when building the app to ship."
                )
            else echo("Release ${app.release} recorded. Run overdub update --check after an edit.")
        }
    }
}

internal class Init : CliktCommand(name = "init") {
    override fun help(context: Context) =
        "Set up Overdub in a Kotlin Multiplatform app and check the result with Gradle."

    private val project by
        option(help = "folder of the Gradle project")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))
    private val module by option(help = "Gradle path of the app module, such as :shared")
    private val release by option(help = "store version, defaults to 1.0.0 for a new app")
    private val dryRun by option(help = "show the proposed build script without changing it").flag()

    override fun run() {
        val root = project.toFile().canonicalFile
        val modules = inspectProject(root)
        val app =
            if (module != null) modules.singleOrNull { it.path == module }
            else modules.singleOrNull { it.release != null } ?: modules.singleOrNull()
        if (app == null)
            stop("Choose the app with --module from " + modules.joinToString { it.path })
        echo(app.description())
        app.checkSetup()
        val name = release ?: app.release ?: "1.0.0"
        if (!Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,99}").matches(name))
            stop("Invalid release '$name'. Use a version such as 1.2.0.")
        if (app.release != null) {
            if (name != app.release)
                stop(
                    "Already configured for ${app.release}. Change release in ${app.build} yourself."
                )
            echo("Overdub is already configured.")
            return
        }
        val file = app.build
        if (
            !file.name.endsWith(".gradle.kts") ||
                !file.isFile ||
                file.canonicalFile != file ||
                !file.toPath().startsWith(root.toPath())
        )
            stop("Set up $file manually. init edits Kotlin build scripts inside $root only.")
        val before = file.readText()
        val after = configureBuild(before, app.version == null, name)
        if (dryRun) {
            echo("Proposed $file")
            echo(after)
            return
        }
        replace(file, before, after)
        try {
            val configured = inspectProject(root).singleOrNull { it.path == app.path }
            if (configured?.release != name || configured.version != cliVersion)
                stop("Gradle did not apply Overdub $cliVersion with release $name to ${app.path}.")
        } catch (e: Exception) {
            replace(file, after, before)
            stop("Setup failed and restored $file. ${e.message}")
        }
        echo(
            "Configured $file. Before you ship, run overdub keygen, set publicKeys and server in overdub { }, and call OverdubApp.start and OverdubApp.UpdateEffect in your app. An app in the store keeps what it was built with."
        )
        echo("Then run overdub release for the build you ship, and commit the manifests.")
    }
}

private fun configureBuild(original: String, addPlugin: Boolean, release: String): String {
    val newline = if ("\r\n" in original) "\r\n" else "\n"
    val result =
        if (addPlugin) {
            val declaration = "id(\"$PLUGIN\") version \"$cliVersion\""
            val plugins =
                Regex("""(?m)^[ \t]*plugins\s*\{[^{}]*}""").findAll(original).singleOrNull()
                    ?: stop(
                        "Add $declaration to the plugins block manually, then run overdub init again."
                    )
            val end = plugins.range.last
            original.substring(0, end).trimEnd() +
                newline +
                "    $declaration" +
                newline +
                original.substring(end)
        } else original
    return result.trimEnd() + newline + newline + "overdub { release = \"$release\" }" + newline
}

/** Never truncate the build script or roll back over an edit made during Gradle configuration. */
private fun replace(file: File, expected: String, updated: String) {
    val temp = Files.createTempFile(file.parentFile.toPath(), ".overdub-", ".tmp")
    try {
        Files.copy(
            file.toPath(),
            temp,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.COPY_ATTRIBUTES,
        )
        temp.toFile().writeText(updated)
        if (file.canonicalFile != file || file.readText() != expected)
            stop("$file changed during setup. Check it before retrying.")
        Files.move(
            temp,
            file.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (e: IOException) {
        stop("Cannot update $file. ${e.message}")
    } finally {
        Files.deleteIfExists(temp)
    }
}
