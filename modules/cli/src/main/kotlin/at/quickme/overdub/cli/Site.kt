package at.quickme.overdub.cli

import at.quickme.overdub.Overdub
import at.quickme.overdub.SignedUpdate
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path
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

/**
 * The folder that a web server shows to the apps: `<build>/<hash>.ovd` for every update, and
 * `<build>/latest` with the name of the current one. Files never change once they are there, except
 * for `latest`.
 */
internal class Site(private val root: Path) {
    /** Signs the [update] with a higher number than everything before it, see [SignedUpdate]. */
    fun publish(build: String, update: ByteArray, key: SigningKey): String {
        // The time needs no memory. If the clock of the last computer was ahead, count on.
        val number = maxOf(System.currentTimeMillis(), (current(build)?.number ?: 0) + 1)
        val signature = key.sign(SignedUpdate.signedPart(number, update))
        val file = SignedUpdate(signature, number, update).toByteArray()
        val name =
            MessageDigest.getInstance("SHA-256").digest(file).toHexString().take(NAME) + ".ovd"
        write(root.resolve(build).resolve(name), file)
        write(root.resolve(build).resolve(LATEST), name.toByteArray())
        return "$build/$name"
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

    private companion object {
        const val LATEST = "latest"
        const val NAME = 32
    }
}

internal class Publish : CliktCommand(name = "publish") {
    override fun help(context: Context) =
        "Signs an update and puts it into a folder that any web server can serve."

    private val update by
        argument(help = "update.ovd from the build").path(mustExist = true, canBeDir = false)
    private val key by
        option(help = "private key of `overdub keygen`")
            .path(mustExist = true, canBeDir = false)
            .required()
    private val to by option(help = "folder of the web server").path(canBeFile = false).required()

    override fun run() {
        val file = UpdateFile.read(update)
        val path = Site(to).publish(file.build, file.payload, SigningKey.read(key))
        echo("$to/$path is now the update for build ${file.build} (${file.module.label})")
    }
}

internal class Withdraw : CliktCommand(name = "withdraw") {
    override fun help(context: Context) =
        "Takes the updates of a build back. Apps run as they were shipped from the start after their next download on."

    private val build by argument(help = "the build, see `overdub inspect`")
    private val key by
        option(help = "private key of `overdub keygen`")
            .path(mustExist = true, canBeDir = false)
            .required()
    private val from by option(help = "folder of the web server").path(mustExist = true).required()

    override fun run() {
        val site = Site(from)
        if (site.current(build) == null)
            throw PrintMessage("there is no update for build $build", 1, true)
        // An update as well, so that nobody without the key can take a repair away from the apps.
        site.publish(build, Overdub.nothing(build), SigningKey.read(key))
        echo("build $build runs as it was shipped")
    }
}
