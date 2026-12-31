package at.quickme.overdub.cli

import at.quickme.overdub.BuildInventory
import at.quickme.overdub.Overdub
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.UniversalUpdate
import at.quickme.overdub.op.Op
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes

/** What an app takes at most, see `Answer.LIMIT` in the runtime. */
private const val LIMIT = 64 * 1024 * 1024

/** Only latest and current.ovd change on publication. Hashed files are immutable. */
internal class Site(private val root: Path) {
    /**
     * Signs the [update] with a higher number than everything before it, see [SignedUpdate].
     *
     * @param last the update to count on from, see [ReleaseKeys.lastOf]
     */
    fun publish(
        build: String,
        update: ByteArray,
        key: SigningKey,
        last: SignedUpdate? = current(build),
    ): String {
        // The time needs no memory. If the clock of the last computer was ahead, count on.
        val number = maxOf(System.currentTimeMillis(), (last?.order ?: 0) + 1)
        if (number >= SignedUpdate.BACK) throw PrintMessage(NO_NUMBER, 1, true)
        val archive = UniversalUpdate.of(update)
        val largest = archive?.files?.values?.maxOfOrNull { it.size } ?: update.size
        if (largest > LIMIT - (1 shl 10)) throw PrintMessage(TOO_LARGE, 1, true)
        if (archive != null) {
            for ((hash, bytes) in archive.files) write(
                root.resolve(build).resolve("$hash.part"),
                bytes,
            )
        }
        val payload = archive?.index ?: update
        val signature = key.sign(SignedUpdate.signedPart(number, payload))
        val file = SignedUpdate(signature, number, payload).toByteArray()
        val name =
            MessageDigest.getInstance("SHA-256").digest(file).toHexString().take(NAME) + ".ovd"
        write(root.resolve(build).resolve(name), file)
        // Preserve the pointer for older clients and publish a single-request endpoint.
        if (archive == null) write(root.resolve(build).resolve("current.ovd"), file)
        write(root.resolve(build).resolve(LATEST), name.toByteArray())
        return "$build/$name"
    }

    fun inventory(inventory: BuildInventory) {
        write(
            root.resolve(inventory.build).resolve("inventory"),
            inventory.data.encodeToByteArray(),
        )
    }

    /** What the apps get at the moment. */
    fun current(build: String): SignedUpdate? {
        val latest = root.resolve(build).resolve(LATEST)
        if (!latest.exists()) return null
        val update = latest.resolveSibling(latest.readText().trim())
        return if (update.isRegularFile()) SignedUpdate.of(update.readBytes()) else null
    }

    /** Nobody ever downloads half a file. */
    private fun write(file: Path, content: ByteArray) {
        file.parent.createDirectories()
        val temporary = Files.createTempFile(file.parent, ".new", "")
        temporary.writeBytes(content)
        // temporary files are private, but a web server has to read this one
        temporary.toFile().setReadable(true, false)
        Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
    }

    internal companion object {
        const val NO_NUMBER =
            "somebody has signed an update with this key and the highest number there is, so " +
                "no app takes another one of it. Use the backup key with --retire-earlier-keys"
        const val TOO_LARGE = "the update has more than 64 MB, which is more than an app takes"
        private const val LATEST = "latest"
        private const val NAME = 32
    }
}

internal class Publish : SigningCommand("publish") {
    override fun help(context: Context) =
        "Signs updates and puts them into a folder that any web server can serve, or sends them to a deployment server as one rollout."

    private val updates by
        argument(
                "update",
                help = "update files, by default those from the last successful overdub update",
            )
            .path(mustExist = true, canBeDir = false)
            .multiple()
    private val key by
        option(help = "private key of `overdub keygen`")
            .path(mustExist = true, canBeDir = false)
            .required()
    private val preview by
        option(help = "publish a portable preview from a universal archive").flag()
    private val to by option(help = "folder of the web server").path(canBeFile = false)
    private val server by
        option(
            help =
                "address of an app on a deployment server, such as https://overdub.example.com/shop"
        )
    private val title by option(help = "for --server: what changes, for people")
    private val before by
        option(
                help =
                    "for --server: the update.ovd to go back to. Without it, back is the app as it was shipped"
            )
            .path(mustExist = true, canBeDir = false)
            .multiple()
    private val undo by
        option(help = "for --server: whether it may take the update back without your key")
            .flag("--no-undo", default = true)

    override fun run() {
        if (preview && server != null) throw UsageError("--preview needs a static site (--to)")
        val selected =
            if (updates.isEmpty())
                Publication(project.toFile().canonicalFile).files(preview, server != null)
            else updates.map { UpdateFile.read(it) }
        val files = selected.map { file ->
            if (preview) {
                if (file.universal == null)
                    throw UsageError("${file.build} is already linked to one build")
                file
            } else file.delivery()
        }
        onlyOneForEachBuild(files)
        val folder = to
        val address = server
        if ((folder == null) == (address == null)) throw UsageError("pass either --to or --server")
        val signing = SigningKey.read(key)
        check(files, signing)
        if (folder != null)
            for (file in files) {
                val last = keys.lastOf(file.build, signing, Site(folder).current(file.build))
                val path = Site(folder).publish(file.build, file.payload, signing, last)
                echo(
                    "$folder/$path is now the update for build ${file.build} (${file.module.label})"
                )
                Site(folder).current(file.build)?.let { echo("Its number is ${it.order}.") }
            }
        if (address != null) {
            val earlier = before.map { UpdateFile.read(it).delivery() }
            val builds = files.map { it.build }
            earlier
                .find { it.build !in builds }
                ?.let {
                    throw UsageError(
                        "--before has an update for ${it.build}, but there is no new one for this build"
                    )
                }
            onlyOneForEachBuild(earlier)
            val old = earlier.associate { it.build to it.payload }
            val shop = DeploymentServer(address)
            val number = shop.nextNumber()
            echo(shop.publish(title ?: lastCommit() ?: "Update", files, signing, old, undo, number))
            echo("Its number is $number.")
            warning(shop, builds)?.let { echo(it, err = true) }
        }
    }

    /** Never stops anything: a repair must not wait for this. */
    private fun warning(shop: DeploymentServer, builds: List<String>): String? {
        val copies =
            try {
                shop.keyClaims()?.copies ?: return null
            } catch (_: PrintMessage) {
                return null
            }
        val missing = keys.trustedBy(builds) - copies.flatten().toSet()
        val safe = "Whoever loses it can never update these apps again. See `overdub key save`."
        return when {
            copies.isEmpty() -> "No copy of the signing keys is stored on the server. $safe"
            missing.isEmpty() -> null
            else ->
                "The apps also trust ${missing.joinToString(" and ")}, and no copy on the server says that it has that key. $safe"
        }
    }

    private fun check(files: List<UpdateFile>, signing: SigningKey) {
        val notes = files.mapNotNull { file ->
            if (!preview)
                keys.check(file.build, signing, to?.let { Site(it).current(file.build) }, retire)
            else keys.checkPreview(file.build, signing, retire)
        }
        notes.distinct().forEach { echo(it, err = true) }
    }

    private fun onlyOneForEachBuild(files: List<UpdateFile>) {
        files
            .groupBy { it.build }
            .values
            .firstOrNull { it.size > 1 }
            ?.let {
                throw UsageError(
                    if (preview)
                        "Two archives for ${it.first().build}. Run `overdub update --release <version>` or pass one archive."
                    else "two updates are for build ${it.first().build}"
                )
            }
    }

    /** What the change is called in Git. */
    private fun lastCommit(): String? =
        try {
            ProcessBuilder("git", "log", "-1", "--format=%s")
                .directory(project.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
                .inputStream
                .bufferedReader()
                .readLine()
        } catch (_: IOException) {
            null
        }
}

internal class Withdraw : SigningCommand("withdraw") {
    override fun help(context: Context) =
        "Takes the updates of builds back. Apps run as they were shipped from the start after their next download on."

    private val builds by
        argument(
                "build",
                help = "the builds, see `overdub inspect`. With --server, name all of the release",
            )
            .multiple(required = true)
    private val key by
        option(help = "private key of `overdub keygen`")
            .path(mustExist = true, canBeDir = false)
            .required()
    private val from by option(help = "folder of the web server").path(mustExist = true)
    private val server by
        option(help = "address of an app on a deployment server. Everybody gets it at once")
    private val leaveOthers by
        option(
                help =
                    "for --server with --retire-earlier-keys: builds that you do not name keep their updates"
            )
            .flag()

    override fun run() {
        val folder = from
        val address = server
        if ((folder == null) == (address == null))
            throw UsageError("pass either --from or --server")
        val signing = SigningKey.read(key)
        if (folder != null) for (build in builds.distinct()) withdraw(build, Site(folder), signing)
        if (address != null) {
            builds
                .mapNotNull { keys.check(it, signing, null, retire) }
                .distinct()
                .forEach { echo(it, err = true) }
            // Only a stolen key has to end everywhere.
            val leave = leaveOthers || !retire
            echo(DeploymentServer(address).withdraw(builds.distinct(), signing, leave))
        }
    }

    private fun withdraw(build: String, site: Site, signing: SigningKey) {
        val current = site.current(build)
        // To end a key, there does not have to be anything to take back.
        if (current == null && !(retire && keys.knows(build)))
            throw PrintMessage("there is no update for build $build", 1, true)
        // An app refuses another format, and would go on with the update that it has.
        val format = current?.let { Overdub.formatOf(it.payload) }
        if (format != null && format != Op.FORMAT)
            throw PrintMessage(
                "the update for build $build has format $format, but this version of overdub " +
                    "writes format ${Op.FORMAT}, which the app does not take. Nothing has " +
                    "changed. Withdraw it with the version of overdub that published it",
                1,
                true,
            )
        // An update as well, so that nobody without the key can take a repair away from the apps.
        keys.check(build, signing, current, retire)?.let { echo(it, err = true) }
        site.publish(build, Overdub.nothing(build), signing, keys.lastOf(build, signing, current))
        echo("build $build runs as it was shipped")
    }
}
