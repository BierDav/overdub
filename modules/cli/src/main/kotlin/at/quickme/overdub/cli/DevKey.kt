package at.quickme.overdub.cli

import computer.iroh.SecretKey
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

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
            val file = fileOf(project)
            if (!file.exists()) return null
            val (secret, public) = file.readLines()
            return DevKey(secret.hexToByteArray(), public)
        }

        /**
         * For a checkout that has not built anything yet: its app is a release from elsewhere, and
         * somebody chooses this computer in it.
         */
        fun create(project: File): DevKey {
            val key = SecretKey.generate()
            val file = fileOf(project)
            file.parentFile.mkdirs()
            // Only its owner can read a temporary file.
            val new = Files.createTempFile(file.parentFile.toPath(), "dev", ".key")
            Files.write(new, listOf(key.toBytes().toHexString(), key.public().toString()))
            try {
                Files.move(new, file.toPath())
            } catch (_: FileAlreadyExistsException) {
                Files.delete(new) // a build was faster, so its key counts
            }
            return checkNotNull(of(project))
        }

        private fun fileOf(project: File) = File(project, ".gradle/overdub/dev.key")
    }
}
