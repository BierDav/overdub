package at.quickme.overdub.server

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Encrypts what only this server may read: sessions in the database, and its cookies. */
class Secrets(secret: String) {
    private val key = SecretKeySpec(sha256("overdub $secret"), "AES")

    fun seal(text: String): String {
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        return encode(nonce + cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(text.toByteArray()))
    }

    /** Null if somebody else made it, or changed it. */
    fun open(sealed: String): String? =
        try {
            val bytes = Base64.getUrlDecoder().decode(sealed)
            if (bytes.size <= NONCE) null
            else
                cipher(Cipher.DECRYPT_MODE, bytes.copyOf(NONCE))
                    .doFinal(bytes, NONCE, bytes.size - NONCE)
                    .decodeToString()
        } catch (_: AEADBadTagException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun cipher(mode: Int, nonce: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG, nonce))
        }

    companion object {
        private const val NONCE = 12
        private const val TAG = 128
        private const val RANDOM = 32
        private val random = SecureRandom()

        fun encode(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun random(): String = encode(ByteArray(RANDOM).also(random::nextBytes))

        fun sha256(text: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

        /** Takes the same time wherever they differ. */
        fun same(a: String, b: String) = MessageDigest.isEqual(sha256(a), sha256(b))
    }
}
