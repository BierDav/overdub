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
 *   one than it has already seen, so nobody can offer it an old update again. The highest of its
 *   bytes is for flags, see [BACK].
 */
@OverdubInternalApi
class SignedUpdate(val signature: ByteArray, val number: Long, val payload: ByteArray) {
    /** It takes others back, so an app must not return to what it had before. */
    val isBack: Boolean
        get() = number and BACK != 0L

    /** To compare with other updates. */
    val order: Long
        get() = orderOf(number)

    /** @param publicKey the point of the key, uncompressed, in Base64 */
    fun isFrom(publicKey: String): Boolean {
        val key =
            pointOf(publicKey) ?: throw PatchError("the public key is not one of `overdub keygen`")
        return verify(listOf(bytesOf(number), payload), signature, key)
    }

    /** The place of the key that has signed it, -1 if it is none of them. */
    fun signerIn(publicKeys: List<String>): Int {
        // A later version may give the other bits a meaning that must not be ignored.
        if (number and (BACK or (BACK - 1)).inv() != 0L)
            throw PatchError("the update needs a newer version of Overdub in the app")
        return publicKeys.indexOfFirst(::isFrom)
    }

    fun toByteArray(): ByteArray =
        MAGIC.encodeToByteArray() +
            byteArrayOf((signature.size shr 8).toByte(), signature.size.toByte()) +
            signature +
            signedPart(number, payload)

    @OverdubInternalApi
    companion object {
        private const val MAGIC = "OVDS"
        private const val START = MAGIC.length + 2
        private const val NUMBER = 8
        private const val KEY_SIZE = 65
        private const val UNCOMPRESSED = 4

        /** Added to the number of an update that takes others back. */
        const val BACK = 1L shl 56

        /** Null if this is not the point of a key in Base64. */
        internal fun pointOf(publicKey: String): ByteArray? {
            val key =
                try {
                    Base64.decode(publicKey)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            return key.takeIf {
                it.size == KEY_SIZE && it[0].toInt() == UNCOMPRESSED && isOnCurve(it)
            }
        }

        /** The number without flags. */
        fun orderOf(number: Long): Long = number and (BACK - 1)

        /** What the signature is made for. */
        fun signedPart(number: Long, payload: ByteArray): ByteArray = bytesOf(number) + payload

        private fun bytesOf(number: Long) =
            ByteArray(NUMBER) { (number shr (8 * (NUMBER - 1 - it))).toByte() }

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

/**
 * Whether [signature] was made for all [parts] in a row with the private part of [publicKey]. An
 * update with images is large, so nobody should have to join them first.
 */
internal expect fun verify(
    parts: List<ByteArray>,
    signature: ByteArray,
    publicKey: ByteArray,
): Boolean
