package at.quickme.overdub

import kotlin.io.encoding.Base64

/**
 * An update with the signature of whoever made it: `OVDS`, two bytes with the length of the
 * signature, the signature (ECDSA with P-256 and SHA-256, as DER), and the update.
 *
 * Both Android and iOS bring this algorithm along, on every version that Compose runs on.
 */
class SignedUpdate(val signature: ByteArray, val payload: ByteArray) {
    /** @param publicKey the point of the key, uncompressed, in Base64 */
    fun isFrom(publicKey: String): Boolean {
        val key =
            try {
                Base64.decode(publicKey)
            } catch (e: IllegalArgumentException) {
                throw PatchError("the public key is not Base64: $e")
            }
        if (key.size != KEY_SIZE || key[0].toInt() != UNCOMPRESSED)
            throw PatchError("the public key is not one of `overdub keygen`")
        return verify(payload, signature, key)
    }

    fun toByteArray(): ByteArray =
        MAGIC.encodeToByteArray() +
            byteArrayOf((signature.size shr 8).toByte(), signature.size.toByte()) +
            signature +
            payload

    companion object {
        private const val MAGIC = "OVDS"
        private const val START = MAGIC.length + 2
        private const val KEY_SIZE = 65
        private const val UNCOMPRESSED = 4

        /** An update without a signature becomes one with an empty signature. */
        fun of(update: ByteArray): SignedUpdate {
            if (update.size < START || update.decodeToString(0, MAGIC.length) != MAGIC)
                return SignedUpdate(ByteArray(0), update)
            val high = update[START - 2].toInt() and 255
            val end = START + (high shl 8 or (update[START - 1].toInt() and 255))
            if (end > update.size) throw PatchError("the update is damaged: signature is cut off")
            return SignedUpdate(
                update.copyOfRange(START, end),
                update.copyOfRange(end, update.size),
            )
        }
    }
}

/** Whether [signature] was made for [payload] with the private part of [publicKey]. */
internal expect fun verify(
    payload: ByteArray,
    signature: ByteArray,
    publicKey: ByteArray,
): Boolean
