package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readBytes

/** Builds of a branch in the installed app, see docs/tracks.md. */
internal fun track(): CliktCommand =
    Track().subcommands(PublishTrack(), NameTrack(), EndTrack(), SetUpTracks(), NewToken())

private class Track : NoOpCliktCommand(name = "track") {
    override fun help(context: Context) =
        "Lets people open the build of a branch in the installed app."
}

private const val SERVER = "address of the app on the deployment server"
private const val MAX_NAME = 100
private val HASH = Regex("[0-9a-f]{40,64}")
private const val MB = 1024L * 1024
private const val BRANCH = "by default the one that is checked out"

/** What the code of a build is, as this checkout knows it. */
internal class Checkout(private val folder: File) {
    fun branch(): String =
        git("branch", "--show-current").ifEmpty {
            throw UsageError("no branch is checked out. Pass --branch")
        }

    /** The branch if there is one, for people who have several checkouts. */
    val name: String
        get() = git("branch", "--show-current").ifEmpty { folder.name }.take(MAX_NAME)

    val commit by lazy { git("rev-parse", "HEAD") }

    /** Whether nobody else could build the same: something is not committed, or not pushed. */
    val hasMore by lazy {
        commit.isNotEmpty() &&
            (git("status", "--porcelain").isNotEmpty() ||
                git("branch", "--remotes", "--contains", "HEAD").isEmpty())
    }

    /** Of the last commit that only this branch has. Main's would say nothing about it. */
    val subject: String
        get() {
            val main = git("rev-parse", "--abbrev-ref", "origin/HEAD")
            val own = if (main.isEmpty()) emptyArray() else arrayOf("--not", main)
            return git("log", "-1", "--no-merges", "--format=%s", "HEAD", *own)
        }

    /** Whether Git keeps this [file]. */
    fun has(file: File) = git("ls-files", "--", file.path).isNotEmpty()

    /** The folder of the repository, empty without one. */
    val top by lazy { git("rev-parse", "--show-toplevel") }

    /** Whether earlier commits are missing, as in most CI jobs. */
    val isShallow by lazy { git("rev-parse", "--is-shallow-repository") == "true" }

    /**
     * The commit that wrote [file], or moved it. With `--follow` a new file that looks like an old
     * one would count as a copy.
     */
    fun lastChangeOf(file: File) = git("log", "-1", "--format=%H", "--", file.path)

    /** Whether this [commit] is here. Another branch or a squash can have lost it. */
    fun knows(commit: String) =
        HASH.matches(commit) && git("rev-parse", "--verify", "--quiet", "$commit^{commit}") != ""

    /**
     * Paths below [top] that are different now, also if that is not committed.
     *
     * @return null if Git cannot say
     */
    fun changedSince(commit: String): List<String>? {
        val changed =
            paths("diff", "--name-only", "--no-renames", "--no-relative", "-z", commit)
                ?: return null
        val new =
            paths("ls-files", "--others", "--exclude-standard", "--full-name", "-z", "--", ":/")
        return new?.let { changed + it }
    }

    /** All paths below [top]. */
    fun files() = paths("ls-files", "--full-name", "-z", "--", ":/").orEmpty()

    /** What was in the file at [path] below [top] before it was deleted. */
    fun deleted(path: String): String {
        val commit = git("log", "-1", "--diff-filter=D", "--format=%H", "--", ":/$path")
        return git("show", (if (commit.isEmpty()) "HEAD" else "$commit^") + ":$path")
    }

    private fun paths(vararg words: String) =
        answer("git", *words)?.split('\u0000')?.filter { it.isNotEmpty() }

    fun change(branch: String, title: String) =
        listOf(
            "branch" to branch,
            "title" to title,
            "commit" to commit,
            "changes" to hasMore.toString(),
        )

    class Pull(val number: Int, val title: String)

    /**
     * The open pull request of a [branch] in the repository `origin`, if `gh` knows one. A fork can
     * have a branch of the same name.
     */
    fun pull(branch: String): Pull? {
        val origin =
            git("remote", "get-url", "origin").ifEmpty {
                return null
            }
        val format =
            """map(select(.isCrossRepository | not)) | .[0] // empty | "\(.number) \(.title)""""
        val answer =
            say(
                "gh",
                "pr",
                "list",
                "--repo",
                origin,
                "--head",
                branch,
                "--state",
                "open",
                "--json",
                "number,title,isCrossRepository",
                "--jq",
                format,
            )
        val number = answer.substringBefore(' ').toIntOrNull() ?: return null
        return Pull(number, answer.substringAfter(' '))
    }

    private fun git(vararg words: String) = say("git", *words)

    /** Empty if there is no such program, or no answer. */
    private fun say(vararg words: String): String = answer(*words).orEmpty()

    private fun answer(vararg words: String): String? {
        val process =
            try {
                ProcessBuilder(*words)
                    .directory(folder)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            } catch (_: java.io.IOException) {
                return null
            }
        val text = process.inputStream.bufferedReader().readText().trim()
        return text.takeIf { process.waitFor() == 0 }
    }
}

private class PublishTrack : CliktCommand(name = "publish") {
    override fun help(context: Context) =
        "Uploads the build of a branch and prints its link. The server signs it, so this needs only a token."

    private val updates by
        argument(help = "update files, by default those from the last successful overdub update")
            .path(mustExist = true, canBeDir = false)
            .multiple()
    private val apk by
        option("--apk", help = "an unsigned release APK, if the change does not fit into an update")
            .path(mustExist = true, canBeDir = false)
    private val server by option(help = SERVER).required()
    private val branch by option(help = BRANCH)
    private val title by option(help = "what changes, for people").default("")
    private val project by
        option(help = "folder of the checkout")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))

    override fun run() {
        if (apk != null && updates.isNotEmpty())
            throw UsageError("Pass either --apk or updates. A track can have both, one by one")
        val root = project.toFile().canonicalFile
        val checkout = Checkout(root)
        val query = checkout.change(branch ?: checkout.branch(), title)
        val shop = DeploymentServer(server)
        val file = apk
        val link =
            if (file != null) send(shop, query, file)
            else {
                val files =
                    if (updates.isEmpty()) Publication(root).files(preview = false, rollout = true)
                    else updates.map { UpdateFile.read(it) }
                shop.uploadTrack(query, files.map { it.delivery().payload })
            }
        echo(link)
    }
}

/** @return the link */
internal fun CliktCommand.send(
    shop: DeploymentServer,
    change: List<Pair<String, String>>,
    apk: Path,
) =
    shop.uploadTrack(change, apk) { size ->
        echo("sends ${megabytes(size)} of ${megabytes(Files.size(apk))} MB", err = true)
    }

private fun megabytes(size: Long) = (size + MB - 1) / MB

private class NameTrack : CliktCommand(name = "name") {
    override fun help(context: Context) =
        "Shows the track under the number of its pull request. A GitHub job can do that as well."

    private val number by argument(help = "of the pull request").int()
    private val server by option(help = SERVER).required()
    private val branch by option(help = BRANCH)
    private val title by option(help = "of the pull request").default("")

    override fun run() {
        val name = branch ?: Checkout(File(".")).branch()
        val query = listOf("branch" to name, "number" to number.toString(), "title" to title)
        echo(DeploymentServer(server).track("pull", query))
    }
}

private class EndTrack : CliktCommand(name = "end") {
    override fun help(context: Context) =
        "Ends a track. Its files stay for a day, and the app offers Main."

    private val server by option(help = SERVER).required()
    private val branch by option(help = BRANCH)

    override fun run() {
        val name = branch ?: Checkout(File(".")).branch()
        echo(DeploymentServer(server).track("end", listOf("branch" to name)))
    }
}

private class SetUpTracks : CliktCommand(name = "setup") {
    override fun help(context: Context) =
        "Gives the server the key that Android knows the app by, and prints the trackKey for the app. Needs a token of the app, which then opens the key, and OVERDUB_KEYSTORE_PASSWORD."

    private val server by option(help = SERVER).required()
    private val applicationId by option("--application-id").required()
    private val versionCode by
        option("--version-code", help = "the one that all release builds of the app share")
            .long()
            .required()
    private val keystore by option().path(mustExist = true, canBeDir = false).required()
    private val alias by option(help = "of the key in the keystore").required()
    private val replace by
        option(
                "--replace",
                help =
                    "make a new trackKey if the token of the first setup is lost. The app needs a new build then, and every computer a new token",
            )
            .flag()

    override fun run() {
        val password =
            currentContext.readEnvvar("OVERDUB_KEYSTORE_PASSWORD")?.takeIf { it.isNotEmpty() }
                ?: throw PrintMessage("Set OVERDUB_KEYSTORE_PASSWORD.", 1, true)
        echo(
            DeploymentServer(server)
                .setUpTracks(
                    applicationId,
                    versionCode,
                    keystore.readBytes(),
                    alias,
                    password,
                    currentContext.readEnvvar("OVERDUB_KEY_PASSWORD") ?: password,
                    replace,
                )
        )
    }
}

private class NewToken : CliktCommand(name = "token") {
    override fun help(context: Context) =
        "Prints a token for a computer that builds branches. Needs the token of the setup in OVERDUB_TOKEN."

    private val name by argument(help = "of the computer")
    private val server by option(help = SERVER).required()

    override fun run() = echo(DeploymentServer(server).tokenForTracks(name))
}
