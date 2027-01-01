package at.quickme.overdub.cli

import at.quickme.overdub.SignedUpdate
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.io.IOException
import java.math.BigInteger
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileStore
import kotlin.io.path.readText

internal class Keygen(private val terminal: () -> Terminal) : CliktCommand(name = "keygen") {
    override fun help(context: Context) =
        "Makes the key that signs your updates and a second one for emergencies, keeps both encrypted in overdub.keys, and prints the public parts for the app."

    private val file by
        argument(help = "where the private key goes").path().default(Path.of("overdub.key"))
    private val copy by
        option("--file", help = "where the encrypted keys go. By default next to the key").path()
    private val server by
        option(
            help =
                "also keep them on a deployment server, such as https://overdub.example.com/shop. Connect the app there first, without a key"
        )
    private val one by
        option(help = "only one key without an encrypted copy, for example for previews").flag()
    private val codes by CodeStores()

    override fun run() {
        val copy =
            copy ?: file.resolveSibling("${file.fileName.toString().removeSuffix(".key")}.keys")
        for (it in if (one) listOf(file) else listOf(file, copy)) if (it.exists())
            throw UsageError("$it exists. Updates of released apps need their key.")
        if (one && server != null) throw UsageError("--one keeps no copy. Use `overdub key save`.")
        val stores = codes.of(if (one) emptySet() else setOf(KeyFile.FIRST, KeyFile.BACKUP))
        val shop = server?.let(::DeploymentServer)
        // before anybody writes codes down
        if (shop != null) mustHaveNoKey(shop)
        val first = SigningKey(newKeyPair().private)
        if (one) {
            writePrivately(file, first.pem)
            echo("The private key is in $file. Keep it secret, and do not commit it.")
            echo()
            echo("To add to publicKeys in overdub { }. A later key ends those before it:")
            echo("\"${first.publicKey}\"")
            return
        }
        val keys = mapOf(KeyFile.FIRST to first, KeyFile.BACKUP to SigningKey(newKeyPair().private))
        val terminal = if (stores.keys == keys.keys) null else terminal()
        keep(keys, copy, terminal, shop, stores)
        // only now, so that nobody uses a key that is not safe yet
        val isWritten =
            try {
                writePrivately(file, first.pem)
                true
            } catch (_: IOException) {
                false
            }
        if (isWritten) echo("$file signs your updates. Keep it secret, and do not commit it.")
        else
            echo(
                "$file cannot be written. Your keys are safe all the same: get this one with `overdub key restore --file $copy --to …` and its code.",
                err = true,
            )
        echo("$copy has both keys, encrypted. The codes open it, that was tried just now.")
        echo(whereKept(copy, server, keys.keys, stores))
        echo()
        echo("For overdub { } in the build file:")
        echo(publicKeysLine(keys))
        if (server != null) {
            echo()
            echo("Enter the first of them in the settings of the app on the server.")
        }
        if (!isWritten) throw ProgramResult(1)
    }

    private fun mustHaveNoKey(shop: DeploymentServer) {
        val claims =
            shop.keyClaims()
                ?: throw PrintMessage(
                    "This server cannot keep keys. Is the address right? A server from before needs an update.",
                    1,
                    true,
                )
        if (claims.current.isNotEmpty())
            throw PrintMessage(
                "The app has the key ${claims.current} on the server already. Updates of released " +
                    "apps need it, so keep that one: overdub key save overdub.key --server …",
                1,
                true,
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
    val channel = java.nio.file.Files.newByteChannel(file, setOf(CREATE_NEW, WRITE), *attributes)
    try {
        channel.use {
            val bytes = java.nio.ByteBuffer.wrap(text.toByteArray())
            while (bytes.hasRemaining()) it.write(bytes)
        }
    } catch (e: IOException) {
        // The disk is full. Half a key is none, and would be in the way the next time.
        file.deleteIfExists()
        throw e
    }
}

/** The private key, a PEM file like those of OpenSSL. */
internal class SigningKey(private val key: PrivateKey) {
    /** What `Overdub.open` takes. A file with the private key need not have it. */
    val publicKey: String by lazy {
        val (x, y) = P256.times((key as ECPrivateKey).s)
        fun bytes(number: BigInteger) = number.toByteArray().takeLast(HALF).toByteArray()
        val point = ByteArray(POINT)
        point[0] = UNCOMPRESSED
        bytes(x).let { it.copyInto(point, 1 + HALF - it.size) }
        bytes(y).let { it.copyInto(point, POINT - it.size) }
        Base64.getEncoder().encodeToString(point)
    }

    val encoded: ByteArray
        get() = key.encoded

    val pem: String
        get() =
            "$START\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(encoded)}\n$END\n"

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
        const val POINT = 65
        private const val HALF = 32
        private const val UNCOMPRESSED: Byte = 4

        fun read(file: Path): SigningKey = parse(file.readText(), "$file")

        /** @param name for the message if it is none */
        fun parse(text: String, name: String): SigningKey {
            if (START !in text)
                throw PrintMessage("$name is not a key of `overdub keygen`", 1, true)
            val bytes = text.substringAfter(START).substringBefore(END)
            try {
                val key =
                    KeyFactory.getInstance("EC")
                        .generatePrivate(PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(bytes)))
                if (!P256.isKey(key as ECPrivateKey))
                    throw PrintMessage("$name is not a P-256 key", 1, true)
                return SigningKey(key)
            } catch (e: GeneralSecurityException) {
                throw PrintMessage("$name is not a P-256 key: ${e.message}", 1, true)
            } catch (e: IllegalArgumentException) {
                throw PrintMessage("$name is not a P-256 key: ${e.message}", 1, true)
            }
        }
    }
}

/** Java makes a public key only together with a private one, or from its own point. */
private object P256 {
    private val parameters =
        AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
    private val p = (parameters.curve.field as ECFieldFp).p

    fun isKey(key: ECPrivateKey) =
        key.params.curve == parameters.curve &&
            key.params.generator == parameters.generator &&
            key.params.order == parameters.order &&
            key.s.signum() > 0 &&
            key.s < parameters.order

    fun times(number: BigInteger): Pair<BigInteger, BigInteger> {
        var sum: Pair<BigInteger, BigInteger>? = null
        for (bit in number.bitLength() - 1 downTo 0) {
            sum = sum?.let { add(it, it) }
            if (number.testBit(bit)) {
                val one = parameters.generator.let { it.affineX to it.affineY }
                sum = sum?.let { add(it, one) } ?: one
            }
        }
        return checkNotNull(sum)
    }

    /** No sum here is the point at infinity: every number is smaller than the order. */
    private fun add(
        a: Pair<BigInteger, BigInteger>,
        b: Pair<BigInteger, BigInteger>,
    ): Pair<BigInteger, BigInteger> {
        val slope =
            if (a == b) tangent(a) else (b.second - a.second) * (b.first - a.first).modInverse(p)
        val x = (slope * slope - a.first - b.first).mod(p)
        return x to (slope * (a.first - x) - a.second).mod(p)
    }

    private fun tangent(a: Pair<BigInteger, BigInteger>) =
        (a.first * a.first * BigInteger.valueOf(3) + parameters.curve.a) *
            (a.second * BigInteger.TWO).modInverse(p)
}
