package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.KeyFactory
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
        "Makes the key that signs your updates, and prints the public part for the app."

    private val file by
        argument(help = "where the private key goes").path().default(Path.of("overdub.key"))

    override fun run() {
        if (file.exists())
            throw UsageError("$file exists. Updates of released apps need their key.")
        val pair =
            KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        writePrivately(file, SigningKey.toPem(pair.private))
        echo("The private key is in $file. Keep it secret and never lose it: an app takes only")
        echo("updates that are signed with the key it was built with. Do not commit it.")
        echo()
        echo("The public key for Updates.start():")
        echo(SigningKey.point(pair.public))
    }

    private fun writePrivately(file: Path, text: String) {
        val folder = file.toAbsolutePath().parent
        val posix = folder.fileStore().supportsFileAttributeView("posix")
        val attributes =
            if (!posix) emptyArray()
            else
                arrayOf(
                    PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")
                    )
                )
        java.nio.file.Files.newByteChannel(file, setOf(CREATE_NEW, WRITE), *attributes).use {
            it.write(java.nio.ByteBuffer.wrap(text.toByteArray()))
        }
    }
}

/** The private key, a PEM file like those of OpenSSL. */
internal class SigningKey(private val key: PrivateKey) {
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
