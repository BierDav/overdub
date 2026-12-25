package at.quickme.overdub.dev

/**
 * A way to the computer that needs no network: an app on the same computer goes there directly, one
 * on an Android device through the cable. iroh finds all others by itself.
 *
 * @param onChange the cable is in or out
 */
internal expect class Way(key: String, onChange: () -> Unit) {
    val address: String

    fun close()
}
