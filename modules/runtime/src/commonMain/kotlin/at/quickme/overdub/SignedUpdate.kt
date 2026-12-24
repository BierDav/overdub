package at.quickme.overdub

import kotlin.io.encoding.Base64

/**
 * An update with the signature of whoever made it: `OVDS`, two bytes with the length of the
 * signature, the signature (ECDSA with P-256 and SHA-256, as DER), eight bytes with the [number],
 * and the update. The signature covers the last two.
 *
 * Both Android and iOS bring this algorithm along, on every version that Compose runs on.
 *
 * @property number grows with every update that is published. An app takes no update with a smaller
 *   one than it has already seen, so nobody can offer it an old update again.
 */
class SignedUpdate(val signature: ByteArray, val number: Long, val payload: ByteArray) {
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
        return verify(signedPart(number, payload), signature, key)
    }

    fun toByteArray(): ByteArray =
        MAGIC.encodeToByteArray() +
            byteArrayOf((signature.size shr 8).toByte(), signature.size.toByte()) +
            signature +
            signedPart(number, payload)

    companion object {
        private const val MAGIC = "OVDS"
        private const val START = MAGIC.length + 2
        private const val NUMBER = 8
        private const val KEY_SIZE = 65
        private const val UNCOMPRESSED = 4

        /** What the signature is made for. */
        fun signedPart(number: Long, payload: ByteArray): ByteArray =
            ByteArray(NUMBER) { (number shr (8 * (NUMBER - 1 - it))).toByte() } + payload

        /** An update without a signature becomes one with an empty signature and number 0. */
        fun of(update: ByteArray): SignedUpdate {
            if (update.size < START || update.decodeToString(0, MAGIC.length) != MAGIC)
                return SignedUpdate(ByteArray(0), 0, update)
            val high = update[START - 2].toInt() and 255
            val end = START + (high shl 8 or (update[START - 1].toInt() and 255))
            if (end + NUMBER > update.size)
                throw PatchError("the update is damaged: signature is cut off")
            var number = 0L
            for (i in end until end + NUMBER) number = number shl 8 or (update[i].toLong() and 255)
            return SignedUpdate(
                update.copyOfRange(START, end),
                number,
                update.copyOfRange(end + NUMBER, update.size),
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
