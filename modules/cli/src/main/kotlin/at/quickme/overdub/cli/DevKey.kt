package at.quickme.overdub.cli

import java.io.File

/**
 * The key pair that a running app knows this computer by. The Gradle plugin makes one for every
 * checkout, see `DevKeySource` there, and puts the public half into the app.
 */
internal class DevKey(val secret: ByteArray, val public: String) {
    /** `overdub-dev` calculates the same one, see `portOf` there. */
    val port = 20_000 + public.take(PREFIX).toLong(HEX).mod(10_000)

    companion object {
        private const val PREFIX = 8
        private const val HEX = 16

        /** Null if the app was built without `overdub-dev`. */
        fun of(project: File): DevKey? {
            val file = File(project, ".gradle/overdub/dev.key")
            if (!file.exists()) return null
            val (secret, public) = file.readLines()
            return DevKey(secret.hexToByteArray(), public)
        }
    }
}
