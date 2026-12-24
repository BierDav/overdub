package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.nio.file.Path

internal class Update : CliktCommand(name = "update") {
    override fun help(context: Context) =
        "Builds the updates for every release that you keep in the folder `overdub`, and says which changes need a store release."

    private val project by
        option(help = "folder of the Gradle project")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))
    private val releases by
        option("--release", help = "such as 1.4.0; without it, all that you keep").multiple()
    private val check by
        option(help = "for pull requests: it is no error if a change needs a store release").flag()
    private val verbose by option(help = "show everything that Gradle prints").flag()

    override fun run() {
        val kept = keptApps(project.toFile().canonicalFile)
        val apps = chosen(kept)
        // Only what this run says may be published, and nothing of an older one.
        kept.forEach { it.updates.deleteRecursively() }
        val seen = HashMap<String, KeptApp>()
        val results =
            apps
                .groupBy { it.release }
                .flatMap { (release, targets) ->
                    echo("building the updates for $release")
                    val runs = runsFor(targets)
                    for (run in runs) build(release, run, run[0].path.takeIf { runs.size > 1 })
                    targets.map { it.result(seen) }
                }
        echo()
        echo(asText(results))
        echo()
        echo(verdict(results))
        val back = takeBack(results)
        if (back != null) echo(back)
        val text = listOfNotNull(verdict(results), back?.let(::escaped), asMarkdown(results))
        summary(text.joinToString("\n\n"))
        if (results.all { it.kind == Kind.NOT_BUILT })
            throw PrintMessage("none of the targets was built", 1, true)
        if (!check) publishable(apps, results)
    }

    private fun chosen(kept: List<KeptApp>): List<KeptApp> {
        if (kept.isEmpty())
            throw PrintMessage(
                "found no release in ${project.toFile().canonicalFile}. Run `./gradlew overdubRelease` for the build that goes to the store, and keep the folder `overdub` in Git.",
                1,
                true,
            )
        val known = kept.map { it.release }.distinct()
        (releases - known.toSet()).firstOrNull()?.let {
            throw UsageError("there is no release $it, only ${known.joinToString()}")
        }
        return kept.filter { releases.isEmpty() || it.release in releases }
    }

    /**
     * One run of Gradle makes the update of a module for one app. So apps that share a module need
     * a run each. All others are in one run, which is faster.
     */
    private fun runsFor(targets: List<KeptApp>): List<List<KeptApp>> {
        val apps = targets.groupBy { it.module }.values.toList()
        val parts = apps.flatMap { app -> app.flatMapTo(HashSet()) { it.parts } }
        return if (parts.size == parts.distinct().size) listOf(targets) else apps
    }

    /**
     * With `overdub.refused=ok`, Gradle fails only if something is wrong: the code does not
     * compile, or the build itself is broken. A change that needs a store release is a file with
     * the reasons.
     *
     * @param app its path if Gradle has to know which app the modules are for
     */
    private fun build(release: String, apps: List<KeptApp>, app: String?) {
        // What is there afterwards is from this run, also for a target that is no longer built.
        apps.forEach { it.built.deleteRecursively() }
        val gradle =
            startGradle(
                project.toFile().canonicalFile,
                apps.map { it.task }.distinct() +
                    listOf("-Poverdub.mode=patch", "-Poverdub.release=$release") +
                    listOfNotNull(app?.let { "-Poverdub.app=:$it" }) +
                    listOf("-Poverdub.refused=ok", "--continue", "--console=plain"),
            )
        gradle.outputStream.close()
        val lines = ArrayList<String>()
        val log = GradleLog(verbose) { echo(it) }
        gradle.inputStream.bufferedReader().forEachLine {
            lines += it
            log.line(it)
        }
        if (gradle.waitFor() == 0) return
        if (!verbose)
            lines.drop(lines.indexOfFirst { it.startsWith("FAILURE") }.coerceAtLeast(0)).forEach {
                echo(it)
            }
        apps.forEach { it.updates.deleteRecursively() } // of the releases before this one
        summary("The updates could not be built. The log says why.")
        throw PrintMessage("Gradle failed, so there are no updates for $release", 1, true)
    }

    private fun publishable(apps: List<KeptApp>, results: List<Result>) {
        if (results.any { it.kind == Kind.UPDATE }) {
            echo("Publish them as one rollout with `overdub publish` and these files:")
            for (updates in apps.map { it.updates }.distinct()) {
                val path = project.resolve(updates.relativeTo(project.toFile().canonicalFile).path)
                echo("  ${path.normalize()}/*/*.ovd")
            }
        }
        if (results.any { it.kind == Kind.REFUSED }) throw ProgramResult(1)
    }

    /** GitHub shows this file on the page of the run. */
    private fun summary(markdown: String) {
        val file = currentContext.readEnvvar("GITHUB_STEP_SUMMARY")
        if (!file.isNullOrEmpty()) File(file).appendText("### Overdub\n\n$markdown\n")
    }
}

/** A target of a release that is kept in Git, so that it can get updates. */
internal class KeptApp(root: File, val module: File, val release: String, val target: String) {
    val path = pathOf(module, root)

    /** The other modules in the app that updates can change, as folders below the release. */
    val parts: Set<String> by lazy {
        val folder = File(module, "overdub/$release")
        folder
            .walk()
            .filter { it.name.endsWith(".manifest") && it.parentFile != folder }
            .mapTo(HashSet()) { it.parentFile.relativeTo(folder).invariantSeparatorsPath }
    }
    val name = listOf(path, target).filter { it.isNotEmpty() }.joinToString(" ")
    val task = taskOf(path, "overdubUpdate")

    /** Where Gradle puts the update, the same place for every release. */
    val built = File(module, "build/overdub/patch/$target")

    /** Where the updates of all releases are collected. */
    val updates = File(module, "build/overdub/updates")

    /** @param seen the builds that already have an update: two releases can contain the same one */
    fun result(seen: MutableMap<String, KeptApp>): Result {
        val refused = File(built, "refused.txt")
        val file = File(built, "update.ovd")
        if (refused.exists()) {
            keep(refused, "txt")
            return Result(this, Kind.REFUSED, "needs a store release", refused.readLines())
        }
        if (!file.exists())
            return Result(
                this,
                Kind.NOT_BUILT,
                "not built, not possible here or no longer a target",
            )
        val update = UpdateFile.read(file.toPath())
        if (update.module.isEmpty)
            return Result(this, Kind.NOTHING, "nothing changed", build = update.build)
        seen[update.build]?.let {
            return Result(this, Kind.UPDATE, "same app as ${it.name} ${it.release}, same update")
        }
        seen[update.build] = this
        keep(file, "ovd")
        keep(File(built, "report.txt"), "txt")
        val size = (update.payload.size + KB - 1) / KB
        fun count(n: Int, what: String) = "$n $what${if (n == 1) "" else "s"}".takeIf { n > 0 }
        val content =
            listOfNotNull(
                "update",
                "$size KB",
                count(update.module.entries.size / 2, "function"),
                count(update.module.texts.size, "text"),
                count(update.module.files.size, "file"),
            )
        return Result(this, Kind.UPDATE, content.joinToString())
    }

    private fun keep(file: File, type: String) {
        file.copyTo(File(updates, "$release/$target.$type"), overwrite = true)
    }

    private companion object {
        const val KB = 1024
    }
}

/** Not those in `build`, which belong to the last build on this computer. */
internal fun keptApps(root: File): List<KeptApp> =
    manifestsIn(root)
        .filter {
            val folder = it.parentFile.parentFile
            folder?.name == "overdub" && folder.parentFile?.name != "build"
        }
        .map {
            val release = it.parentFile
            val module = release.parentFile.parentFile
            KeptApp(root, module, release.name, it.name.removeSuffix(".manifest"))
        }
        .sortedWith(compareBy({ it.release }, { it.name }))
        .toList()

internal enum class Kind {
    UPDATE,
    REFUSED,
    NOTHING,
    NOT_BUILT,
}

/**
 * @property reasons why it needs a store release, from the compiler plugin and the library check
 * @property build only if nothing changed
 */
internal class Result(
    val app: KeptApp,
    val kind: Kind,
    val text: String,
    val reasons: List<String> = emptyList(),
    val build: String = "",
) {
    /** The first ones, because a new version of a library can have a long list. */
    val shown: List<String>
        get() =
            if (reasons.size <= SHOWN) reasons
            else
                reasons.take(SHOWN) +
                    "and ${reasons.size - SHOWN} more, see ${app.release}/${app.target}.txt in build/overdub/updates"

    private companion object {
        const val SHOWN = 5
    }
}

internal fun verdict(results: List<Result>): String {
    val kinds = results.map { it.kind }.toSet()
    val rest = if (Kind.NOT_BUILT in kinds) " Not every target was built." else ""
    return when {
        Kind.REFUSED in kinds && Kind.UPDATE in kinds ->
            "This can go out as an update for some apps. The others need a store release."
        Kind.REFUSED in kinds -> "This needs a store release."
        Kind.UPDATE in kinds -> "This can go out as an update."
        Kind.NOTHING in kinds -> "Nothing changed in the app."
        else -> "Nothing was built."
    } + rest
}

/** Without an update there is nothing to publish, so an earlier one stays on the devices. */
internal fun takeBack(results: List<Result>): String? {
    val same = results.filter { it.kind == Kind.NOTHING }
    if (same.isEmpty()) return null
    val builds = same.joinToString { "${it.build} (${it.app.name} ${it.app.release})" }
    return "Where nothing changed, devices keep an update that you published before. " +
        "Take it back in the console of the deployment server, or with overdub withdraw and the build: $builds"
}

internal fun asText(results: List<Result>): String {
    val rows =
        listOf(listOf("release", "target", "result")) +
            results.map { listOf(it.app.release, it.app.name, it.text) }
    val release = rows.maxOf { it[0].length }
    val target = rows.maxOf { it[1].length }
    val lines = rows.map { "${it[0].padEnd(release)}  ${it[1].padEnd(target)}  ${it[2]}" }
    val reasons = listOf(emptyList<String>()) + results.map { r -> r.shown.map { "    $it" } }
    return lines.zip(reasons) { line, more -> listOf(line) + more }.flatten().joinToString("\n")
}

internal fun asMarkdown(results: List<Result>): String =
    "| Release | Target | Result |\n| --- | --- | --- |\n" +
        results.joinToString("\n") {
            val result = (listOf(escaped(it.text)) + it.shown.map(::literally)).joinToString("<br>")
            "| ${literally(it.app.release)} | ${literally(it.app.name)} | $result |"
        }

/**
 * Names and messages come from the pull request, so nothing in them may become a link, a picture or
 * another row. As numbers, characters never mean anything in Markdown or HTML.
 */
private fun escaped(text: String): String = buildString {
    text.codePoints().forEach {
        if (Character.isLetterOrDigit(it) || it == ' '.code || it == ','.code) appendCodePoint(it)
        else append("&#").append(it).append(';')
    }
}

private fun literally(text: String) = "<code>${escaped(text)}</code>"
