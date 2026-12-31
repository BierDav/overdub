package at.quickme.overdub.cli

import at.quickme.overdub.SignedUpdate
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlin.io.path.exists
import kotlin.io.path.fileStore
import kotlin.io.path.readText

internal class Keygen : CliktCommand(name = "keygen") {
    override fun help(context: Context) =
        "Makes the key that signs your updates and a second one for emergencies, and prints the public parts for the app."

    private val file by
        argument(help = "where the private key goes").path().default(Path.of("overdub.key"))
    private val one by option(help = "only one key, to add to those that you have").flag()

    override fun run() {
        val files = if (one) listOf(file) else listOf(file, backupOf(file))
        for (it in files) if (it.exists())
            throw UsageError("$it exists. Updates of released apps need their key.")
        val keys = files.map { place ->
            val pair = newKeyPair()
            writePrivately(place, SigningKey.toPem(pair.private))
            "\"${SigningKey.point(pair.public)}\""
        }
        if (one) {
            echo("The private key is in $file. Keep it secret, and do not commit it.")
            echo()
            echo("To add to publicKeys in overdub { }. A later key ends those before it:")
            echo(keys.single())
            return
        }
        echo("$file signs your updates. Keep it secret, and do not commit it.")
        echo("${files.last()} is for the day when the first one is lost or stolen. Move it to a")
        echo("safe place without a network now. An app that gets an update signed with it never")
        echo("takes one of the first key again.")
        echo()
        echo("For overdub { } in the build file:")
        echo(keys.joinToString(prefix = "publicKeys = listOf(", postfix = ")"))
    }

    private fun backupOf(file: Path): Path {
        val name = file.fileName.toString()
        val end = name.substringAfterLast('.', "")
        return file.resolveSibling(
            name.removeSuffix(".$end") + ".backup" + if (end.isEmpty()) "" else ".$end"
        )
    }
}

internal fun newKeyPair(): KeyPair =
    KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()

/** Only its owner can read it. */
internal fun writePrivately(file: Path, text: String) {
    val folder = file.toAbsolutePath().parent
    val posix = folder.fileStore().supportsFileAttributeView("posix")
    val attributes =
        if (!posix) emptyArray()
        else
            arrayOf(
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            )
    java.nio.file.Files.newByteChannel(file, setOf(CREATE_NEW, WRITE), *attributes).use {
        it.write(java.nio.ByteBuffer.wrap(text.toByteArray()))
    }
}

/** The private key, a PEM file like those of OpenSSL. */
internal class SigningKey(private val key: PrivateKey) {
    /** The place of its public part in [publicKeys], -1 if it is not there. */
    fun placeIn(publicKeys: List<String>): Int {
        val probe = "overdub".toByteArray()
        return SignedUpdate(sign(SignedUpdate.signedPart(0, probe)), 0, probe).signerIn(publicKeys)
    }

    fun sign(payload: ByteArray): ByteArray =
        with(Signature.getInstance("SHA256withECDSA")) {
            initSign(key)
            update(payload)
            sign()
        }

    companion object {
        private const val START = "-----BEGIN PRIVATE KEY-----"
        private const val END = "-----END PRIVATE KEY-----"
        private const val POINT = 65
        private const val P256 = 256

        fun read(file: Path): SigningKey {
            val text = file.readText()
            if (START !in text)
                throw PrintMessage("$file is not a key of `overdub keygen`", 1, true)
            val bytes = text.substringAfter(START).substringBefore(END)
            try {
                val key =
                    KeyFactory.getInstance("EC")
                        .generatePrivate(PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(bytes)))
                if ((key as ECPrivateKey).params.order.bitLength() != P256)
                    throw PrintMessage("$file is not a P-256 key", 1, true)
                return SigningKey(key)
            } catch (e: GeneralSecurityException) {
                throw PrintMessage("$file is not a P-256 key: ${e.message}", 1, true)
            } catch (e: IllegalArgumentException) {
                throw PrintMessage("$file is not a P-256 key: ${e.message}", 1, true)
            }
        }

        fun toPem(key: PrivateKey): String =
            "$START\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.encoded)}\n$END\n"

        /** What `Overdub.open` takes: the end of the X.509 form is the point itself. */
        fun point(key: PublicKey): String =
            Base64.getEncoder().encodeToString(key.encoded.takeLast(POINT).toByteArray())
    }
}
