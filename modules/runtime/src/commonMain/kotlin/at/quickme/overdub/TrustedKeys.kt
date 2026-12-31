package at.quickme.overdub

/**
 * The public keys in an app, the one for every day first and the one from the safe last.
 *
 * A key takes the place of all before it. Whoever has stolen the first one can sign an update with
 * the highest number there is, so numbers alone could not stop them. That is why updates are
 * compared by the place of their key first. The app remembers the highest update it has seen, and
 * with it the key.
 */
internal class TrustedKeys(keys: List<String>) {
    /** A copy: the app may go on with its list. */
    private val keys = keys.toList()

    init {
        require(keys.isNotEmpty()) { "Overdub needs a public key, see `overdub keygen`" }
        require(keys.size <= MAX) { "Overdub takes at most $MAX public keys" }
        require(keys.toSet().size == keys.size) { "Overdub has the same public key twice" }
        for (key in keys) require(SignedUpdate.pointOf(key) != null) {
            "This is no public key of `overdub keygen`: $key"
        }
    }

    /** Different for every other list, also for another order. */
    val id: String
        get() = digest(keys.joinToString("\n").encodeToByteArray())

    /** What updates are compared by. Throws [PatchError] if none of the keys has signed it. */
    fun orderOf(update: SignedUpdate): Long {
        val place = update.signerIn(keys)
        if (place < 0) throw PatchError("the update is not signed with a key of this app")
        return place.toLong() shl NUMBER or update.order
    }

    fun open(update: ByteArray, host: OverdubHost, file: (String) -> ByteArray?): Module =
        Overdub.open(update, keys, host, file)

    companion object {
        private const val MAX = 8

        /** The bits of [SignedUpdate.order]. */
        private const val NUMBER = 56

        fun placeOf(order: Long): Int = (order ushr NUMBER).toInt()

        /** The number that the update was published with. */
        fun numberOf(order: Long): Long = SignedUpdate.orderOf(order)
    }
}
