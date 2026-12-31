package at.quickme.overdub.cli

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Opens one key in a [KeyFile]. Nobody can guess it: it has 130 random bits. The last two
 * characters find typing errors.
 *
 * @property text as it is shown, also what `openssl` asks for
 */
internal class RecoveryCode private constructor(val text: String) {
    /** A key of its own for [what], so that a checksum says nothing about what encrypts. */
    fun keyFor(what: String): Mac {
        val key = hmac(text.toByteArray()).doFinal(what.toByteArray())
        return hmac(key)
    }

    private fun hmac(key: ByteArray) =
        Mac.getInstance(HMAC).apply { init(SecretKeySpec(key, HMAC)) }

    /** Not the code: exceptions and logs must not have it. */
    override fun toString() = "a recovery code"

    companion object {
        /** Without I, L, O and U, which look like others. */
        private const val LETTERS = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private const val RANDOM = 26
        private const val CHECK = 2
        private const val GROUP = 4
        private const val BITS = 5
        private const val HMAC = "HmacSHA256"

        fun make(random: SecureRandom = SecureRandom()): RecoveryCode {
            val letters = String(CharArray(RANDOM) { LETTERS[random.nextInt(LETTERS.length)] })
            return RecoveryCode(shown(letters + checkOf(letters)))
        }

        /** What somebody has typed, null if there is a mistake in it. */
        fun read(typed: String): RecoveryCode? {
            val letters =
                typed
                    .uppercase()
                    .filterNot { it == '-' || it.isWhitespace() }
                    .replace('O', '0')
                    .replace('I', '1')
                    .replace('L', '1')
            if (letters.length != RANDOM + CHECK || letters.any { it !in LETTERS }) return null
            if (checkOf(letters.take(RANDOM)) != letters.takeLast(CHECK)) return null
            return RecoveryCode(shown(letters))
        }

        private fun shown(letters: String) = letters.chunked(GROUP).joinToString("-")

        private fun checkOf(letters: String): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(letters.toByteArray())
            return String(CharArray(CHECK) { LETTERS[hash[it].toInt() and (1 shl BITS) - 1] })
        }
    }
}
