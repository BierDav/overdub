package at.quickme.overdub.cli

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.EncryptedPrivateKeyInfo
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.PBEParameterSpec

/**
 * `overdub.keys`: the private keys of an app, each encrypted with a [RecoveryCode] of its own, see
 * ADR 0026. Whoever has the file without a code has nothing, so a server may keep it.
 *
 * The keys are in the standard format that `openssl pkcs8` opens. That one does not notice changes.
 * So each has a checksum that only somebody with its code can make. Nothing of a key is used before
 * its checksum is right.
 */
internal class KeyFile private constructor(private val entries: List<Entry>) {
    /**
     * @property place 1 for the key that signs every update, 2 for the one for emergencies
     * @property publicKey what the file claims. Only [open] knows whether it is true
     */
    class Entry(
        val place: Int,
        val publicKey: String,
        val sealed: ByteArray,
        val checksum: ByteArray,
    )

    /**
     * @property isOtherIntact whether nobody has changed or removed the other key in the file
     * @property backup the public key of the key after this one, null if there is none. It is true
     *   if [isOtherIntact], also without the code of that key
     */
    class Opened(val key: SigningKey, val isOtherIntact: Boolean, val backup: String?)

    /** The public keys by their place. The file only claims to have them. */
    val claims: Map<Int, String>
        get() = entries.associate { it.place to it.publicKey }

    /** The key at the [place], null if there is none or the [code] does not open it. */
    fun open(place: Int, code: RecoveryCode): Opened? {
        val entry = entries.find { it.place == place } ?: return null
        val parts = entry.checksum.takeIf { it.size == 2 * CHECKSUM } ?: return null
        val own = checksum(code, OWN, entry.fields())
        if (!MessageDigest.isEqual(own, parts.copyOf(CHECKSUM))) return null
        val key = decrypt(entry.sealed, code) ?: return null
        // as an app will do it, so that the key is proven and not only read
        if (key.placeIn(listOf(entry.publicKey)) != 0) return null
        val later = entries.filter { it.place > place }
        val others = checksum(code, OTHERS, later.fields())
        val isIntact = MessageDigest.isEqual(others, parts.copyOfRange(CHECKSUM, 2 * CHECKSUM))
        return Opened(key, isIntact, later.firstOrNull()?.publicKey)
    }

    override fun toString() = buildString {
        appendLine(FIRST_LINE)
        appendLine("# The private keys of an app, encrypted. Each has a recovery code of its own.")
        appendLine("# `overdub key restore` opens them, or for the first one also:")
        appendLine("# openssl pkcs8 -in overdub.keys -out overdub.key")
        for (it in entries) {
            appendLine()
            appendLine("key ${it.place}")
            appendLine("public ${it.publicKey}")
            appendLine("checksum ${Base64.getEncoder().encodeToString(it.checksum)}")
            appendLine(START)
            appendLine(Base64.getMimeEncoder(LINE, "\n".toByteArray()).encodeToString(it.sealed))
            appendLine(END)
        }
    }

    companion object {
        const val FIRST = 1
        const val BACKUP = 2
        /** What a server takes, see its `KeyCopies`. A file with two keys has about 1 KB. */
        const val MAX_SIZE = 16 * 1024

        private const val FIRST_LINE = "overdub keys 1"
        private const val START = "-----BEGIN ENCRYPTED PRIVATE KEY-----"
        private const val END = "-----END ENCRYPTED PRIVATE KEY-----"
        private const val LINE = 64
        private const val CHECKSUM = 32
        private const val OWN = "overdub.keys 1, this key"
        private const val OTHERS = "overdub.keys 1, the keys after it"
        private const val CIPHER = "PBEWithHmacSHA256AndAES_256"
        /** Its name in the standard, 1.2.840.113549.1.5.13. */
        private val PBES2 = "06092a864886f70d01050d".hexToByteArray()
        private const val SEQUENCE = 0x30
        private const val OCTET_STRING = 0x04
        private const val SALT = 16
        private const val IV = 16
        /** Nobody can guess a code, so this is only for whoever looks at the file. */
        private const val ROUNDS = 600_000

        /** @param keys by their place, each with the code that will open it */
        fun seal(keys: Map<Int, Pair<SigningKey, RecoveryCode>>): KeyFile {
            require(keys.isNotEmpty() && keys.keys.all { it == FIRST || it == BACKUP })
            val entries = mutableListOf<Entry>()
            // the last one first, because the checksum of the first covers what comes after it
            for ((place, sealed) in keys.toSortedMap(reverseOrder())) {
                val (key, code) = sealed
                val entry = Entry(place, key.publicKey, encrypt(key, code), ByteArray(0))
                val sum =
                    checksum(code, OWN, entry.fields()) + checksum(code, OTHERS, entries.fields())
                entries.add(0, Entry(place, key.publicKey, entry.sealed, sum))
            }
            return KeyFile(entries)
        }

        /**
         * The file of a server has all copies of an app, one after the other. Junk between them is
         * left out: somebody may have put it there to hide the others.
         */
        fun readAll(text: String): List<KeyFile> {
            val copies = mutableListOf<StringBuilder>()
            for (line in text.lineSequence()) {
                if (line.trim() == FIRST_LINE) copies += StringBuilder()
                copies.lastOrNull()?.appendLine(line)
            }
            return copies.mapNotNull { read(it.toString()) }
        }

        /** Null if it is not such a file. It can come from a server, so anything can be in it. */
        fun read(text: String): KeyFile? {
            if (text.length > MAX_SIZE) return null
            val lines = text.lines().map(String::trim).filterNot { it.isEmpty() || it[0] == '#' }
            if (lines.firstOrNull() != FIRST_LINE) return null
            val entries = mutableListOf<Entry>()
            var rest = lines.drop(1)
            while (rest.isNotEmpty()) {
                val end = rest.indexOf(END)
                if (end < 0) return null
                entries += entry(rest.take(end)) ?: return null
                rest = rest.drop(end + 1)
            }
            val places = entries.map { it.place }
            if (places.isEmpty() || places != places.distinct().sorted()) return null
            return KeyFile(entries)
        }

        private fun entry(lines: List<String>): Entry? {
            fun value(line: Int, name: String) =
                lines.getOrNull(line)?.takeIf { it.startsWith("$name ") }?.substringAfter(' ')
            val place = value(0, "key")?.toIntOrNull()?.takeIf { it == FIRST || it == BACKUP }
            val publicKey = value(1, "public")?.takeIf { bytes(it)?.size == SigningKey.POINT }
            val checksum = value(2, "checksum")?.let(::bytes)
            if (lines.getOrNull(3) != START) return null
            val sealed = bytes(lines.drop(4).joinToString(""))
            if (place == null || publicKey == null || checksum == null || sealed == null)
                return null
            return Entry(place, publicKey, sealed, checksum)
        }

        private fun bytes(text: String): ByteArray? =
            try {
                // Java also takes text that nobody has written like this
                Base64.getDecoder().decode(text).takeIf {
                    Base64.getEncoder().encodeToString(it) == text
                }
            } catch (_: IllegalArgumentException) {
                null
            }

        private fun checksum(code: RecoveryCode, what: String, fields: ByteArray): ByteArray =
            code.keyFor(what).also { mac: Mac -> mac.update(fields) }.doFinal()

        private fun Entry.fields(): ByteArray = listOf(this).fields(ofThemselves = true)

        /** Everything with its length, so that no two lists look the same. */
        private fun List<Entry>.fields(ofThemselves: Boolean = false): ByteArray {
            val bytes = ByteArrayOutputStream()
            with(DataOutputStream(bytes)) {
                writeInt(this@fields.size)
                for (it in this@fields) {
                    writeInt(it.place)
                    val sum = if (ofThemselves) ByteArray(0) else it.checksum
                    for (part in listOf(it.publicKey.toByteArray(), it.sealed, sum)) {
                        writeInt(part.size)
                        write(part)
                    }
                }
            }
            return bytes.toByteArray()
        }

        private fun encrypt(key: SigningKey, code: RecoveryCode): ByteArray {
            val random = SecureRandom()
            val salt = ByteArray(SALT).also(random::nextBytes)
            val iv = IvParameterSpec(ByteArray(IV).also(random::nextBytes))
            val cipher = Cipher.getInstance(CIPHER)
            val parameters = PBEParameterSpec(salt, ROUNDS, iv)
            cipher.init(Cipher.ENCRYPT_MODE, secret(code), parameters)
            // Java 25.0.5 writes the wrong hash if EncryptedPrivateKeyInfo puts this together
            val algorithm = sequence(PBES2, cipher.parameters.encoded)
            return sequence(algorithm, der(OCTET_STRING, cipher.doFinal(key.encoded)))
        }

        private fun sequence(vararg parts: ByteArray) = der(SEQUENCE, parts.reduce(ByteArray::plus))

        /** The size of a key needs one or two bytes. */
        private fun der(type: Int, content: ByteArray): ByteArray {
            val size = content.size
            val head =
                when {
                    size < 0x80 -> intArrayOf(type, size)
                    size < 0x100 -> intArrayOf(type, 0x81, size)
                    else -> intArrayOf(type, 0x82, size shr 8, size)
                }
            return head.map { it.toByte() }.toByteArray() + content
        }

        private fun decrypt(sealed: ByteArray, code: RecoveryCode): SigningKey? =
            try {
                val info = EncryptedPrivateKeyInfo(sealed)
                val cipher = Cipher.getInstance(info.algParameters.toString())
                cipher.init(Cipher.DECRYPT_MODE, secret(code), info.algParameters)
                SigningKey(KeyFactory.getInstance("EC").generatePrivate(info.getKeySpec(cipher)))
            } catch (_: GeneralSecurityException) {
                null
            } catch (_: IOException) {
                null
            }

        private fun secret(code: RecoveryCode) =
            SecretKeyFactory.getInstance(CIPHER).generateSecret(PBEKeySpec(code.text.toCharArray()))
    }
}
