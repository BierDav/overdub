package at.quickme.overdub.apk

import at.quickme.overdub.PatchError
import at.quickme.overdub.SignedUpdate
import java.security.MessageDigest
import java.util.Base64

/**
 * What a link asks for. It never says where code comes from: server and keys are those of the
 * installed app, and a computer has to be known to it.
 */
sealed interface OverdubLink {
    data class Track(val name: String) : OverdubLink

    /**
     * A checkout on a computer, from `overdub dev --link`.
     *
     * @property key the public key of the checkout, see `OverdubDev`
     * @property computer the public key of the computer, which stays the same for all checkouts
     * @property name what people know the checkout by, such as its branch
     */
    data class Dev(
        val key: String,
        val computer: String,
        val signature: String,
        val name: String,
    ) : OverdubLink {
        /** Whether this checkout is on this computer. Nobody else could sign that. */
        val isGenuine: Boolean
            get() =
                try {
                    val point = Base64.getEncoder().encodeToString(decoder.decode(computer))
                    SignedUpdate(decoder.decode(signature), 0, statement(key, name)).isFrom(point)
                } catch (_: PatchError) {
                    false
                } catch (_: IllegalArgumentException) {
                    false
                }

        /** Short enough to compare it with what the computer shows. */
        val fingerprint: String
            get() = fingerprint(computer)

        override fun toString() =
            "$key.$computer.$signature.${encoder.encodeToString(name.encodeToByteArray())}"
    }

    companion object {
        private val decoder = Base64.getUrlDecoder()
        private val encoder = Base64.getUrlEncoder().withoutPadding()
        private val dev =
            Regex(
                "([0-9a-f]{64})\\.([A-Za-z0-9_-]{87})\\.([A-Za-z0-9_-]{80,100})\\.([A-Za-z0-9_-]{1,400})"
            )

        private fun statement(key: String, name: String) =
            "overdub dev $key $name".encodeToByteArray()

        fun fingerprint(computer: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(computer.encodeToByteArray())
                .toHexString()
                .take(12)
                .chunked(4)
                .joinToString("-")

        /**
         * @param key of the checkout
         * @param name of the checkout, see [Dev.name]
         * @param point the public key of the computer, uncompressed
         * @param sign with its private key
         */
        fun dev(key: String, name: String, point: ByteArray, sign: (ByteArray) -> ByteArray): Dev =
            Dev(
                key,
                encoder.encodeToString(point),
                encoder.encodeToString(sign(SignedUpdate.signedPart(0, statement(key, name)))),
                name,
            )

        private fun nameOf(text: String): String? =
            try {
                decoder.decode(text).decodeToString().takeIf { name ->
                    name.none(Char::isISOControl)
                }
            } catch (_: IllegalArgumentException) {
                null
            }

        /**
         * Null if it is none of this app.
         *
         * @param server the address of the app on the deployment server
         */
        fun parse(text: String, applicationId: String, server: String): OverdubLink? {
            val scheme = "overdub://$applicationId/"
            val address = server.trimEnd('/') + "/"
            val path =
                when {
                    text.startsWith(scheme) -> text.removePrefix(scheme)
                    text.startsWith(address) ->
                        text.removePrefix(address).replaceFirst("dev#", "dev/")
                    else -> return null
                }
            val (kind, value) = path.split('/', limit = 2).takeIf { it.size == 2 } ?: return null
            return when (kind) {
                "track" ->
                    value.substringBefore('?').substringBefore('#').takeIf(::isTrack)?.let(::Track)
                "dev" ->
                    dev.matchEntire(value)?.destructured?.let { (key, computer, signature, name) ->
                        Dev(key, computer, signature, nameOf(name) ?: return null)
                    }
                else -> null
            }
        }
    }
}
