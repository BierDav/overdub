package at.quickme.overdub.gradle

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

/**
 * The public key that a debug build of the app finds `overdub dev` by. The first build of a
 * checkout makes the key pair. It stays the same after that, because an installed app cannot learn
 * another one: that is why it is not in the build folder, which `clean` deletes.
 */
abstract class DevKeySource : ValueSource<String, DevKeySource.Parameters> {
    interface Parameters : ValueSourceParameters {
        /** `DevKey` in the command line tool reads it: the secret half, then the public one. */
        val file: RegularFileProperty
    }

    override fun obtain(): String {
        val file = parameters.file.get().asFile
        if (!file.exists()) create(file)
        return file.readLines()[1]
    }

    private fun create(file: File) {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        // Both encodings end with the key itself.
        val halves =
            listOf(pair.private.encoded, pair.public.encoded).map { bytes ->
                bytes.takeLast(SIZE).joinToString("") { "%02x".format(it) }
            }
        val dir = file.parentFile.apply { mkdirs() }.toPath()
        val new = Files.createTempFile(dir, "dev", ".key")
        if ("posix" in new.fileSystem.supportedFileAttributeViews())
            Files.setPosixFilePermissions(new, PosixFilePermissions.fromString("rw-------"))
        Files.write(new, halves)
        try {
            // whole or not at all
            Files.move(new, file.toPath())
        } catch (_: FileAlreadyExistsException) {
            Files.delete(new) // another build was faster, so its key counts
        }
    }

    private companion object {
        const val SIZE = 32
    }
}
