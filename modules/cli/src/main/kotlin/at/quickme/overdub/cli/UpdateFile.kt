package at.quickme.overdub.cli

import at.quickme.overdub.Module
import at.quickme.overdub.Overdub
import at.quickme.overdub.PatchError
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.UniversalUpdate
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.readBytes

/** An update outside of its app: everything can be read, nothing can run. */
internal class UpdateFile(private val signed: SignedUpdate, file: Path? = null) {
    private val index = UniversalUpdate.of(signed.payload)
    private val unpacked = index?.unpack { hash ->
        file?.resolveSibling("$hash.part")?.takeIf { it.toFile().isFile }?.readBytes()
    }
    val payload: ByteArray =
        if (index != null && index.files.isEmpty()) index.index + checkNotNull(unpacked)
        else signed.payload
    val universal = if (payload === signed.payload) index else UniversalUpdate.of(payload)
    val isSigned = signed.signature.isNotEmpty()
    /** What `Updates.running` says in an app with it. */
    val number: Long = signed.order
    val published: Instant = Instant.ofEpochMilli(signed.order)
    val module: Module = Overdub.inspect(unpacked ?: payload)
    val build: String = module.hostId

    init {
        if (universal != null && universal.family != build)
            throw PatchError("the index and its files name different builds")
    }

    fun delivery(): UpdateFile = universal?.let { parse(it.forBuild()) } ?: this

    fun isFrom(publicKey: String) = signed.isFrom(publicKey)

    companion object {
        fun parse(bytes: ByteArray) = UpdateFile(SignedUpdate.of(bytes))

        fun read(file: Path): UpdateFile =
            try {
                UpdateFile(SignedUpdate.of(file.readBytes()), file)
            } catch (e: PatchError) {
                throw PrintMessage("$file: ${e.message}", 1, true)
            }
    }
}

internal class Inspect : CliktCommand(name = "inspect") {
    override fun help(context: Context) = "Shows what is in an update."

    private val file by argument().path(mustExist = true, canBeDir = false)
    private val functions by option(help = "list the functions, too").flag()

    override fun run() {
        val update = UpdateFile.read(file)
        val m = update.module
        echo("for build   ${update.build} (${m.label})")
        echo("signed      ${if (update.isSigned) "yes, `overdub verify` checks by whom" else "no"}")
        if (update.isSigned) echo("published   ${update.published}, number ${update.number}")
        echo("size        ${update.payload.size} bytes")
        echo("replaces    ${m.entries.size / 2} functions of the app")
        echo(
            "contains    ${m.fns.size} functions, ${m.classes.size} classes, " +
                "${m.texts.size} texts, ${m.files.size} files"
        )
        for (f in m.files) echo("  ${f.path}, " + if (f.isRemoved) "removed" else "${f.size} bytes")
        echo("takes over  ${takesOver(m)}")
        if (functions) for (f in m.fns) echo("  ${f.name}")
    }

    private fun takesOver(m: Module) =
        if (m.isEmpty) "nothing, the app runs as it was shipped"
        else if (m.live and 1 != 0) "at the next start, because it replaces classes"
        else "at once or at the next start"
}

internal class Verify : CliktCommand(name = "verify") {
    override fun help(context: Context) = "Checks who signed an update."

    private val file by argument().path(mustExist = true, canBeDir = false)
    private val publicKey by option(help = "the public key in the app").required()

    override fun run() {
        val good =
            try {
                UpdateFile.read(file).isFrom(publicKey)
            } catch (e: PatchError) {
                throw PrintMessage(e.message.orEmpty(), 1, true)
            }
        if (!good) throw PrintMessage("$file is not signed with this key", 1, true)
        echo("the signature is good")
    }
}
