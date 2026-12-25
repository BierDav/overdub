package at.quickme.overdub.gradle

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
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

    override fun obtain(): String = publicKeyIn(parameters.file.get().asFile)
}

internal fun publicKeyIn(file: File): String {
    if (!file.exists()) createKey(file)
    return file.readLines()[1]
}

private fun createKey(file: File) {
    val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    // Both encodings end with the key itself.
    val halves =
        listOf(pair.private.encoded, pair.public.encoded).map { bytes ->
            bytes.takeLast(KEY_SIZE).joinToString("") { "%02x".format(it) }
        }
    val dir = file.parentFile.apply { mkdirs() }.toPath()
    // Only its owner can read a temporary file.
    val new = Files.createTempFile(dir, "dev", ".key")
    Files.write(new, halves)
    try {
        // Moving it could replace the key of another build, which an app may already have.
        linkOrMove(new, file.toPath())
    } catch (_: FileAlreadyExistsException) {
        // another build was faster, so its key counts
    } finally {
        Files.deleteIfExists(new)
    }
}

/** Not every disk has links. */
private fun linkOrMove(from: Path, to: Path) {
    try {
        Files.createLink(to, from)
    } catch (e: FileAlreadyExistsException) {
        throw e
    } catch (_: UnsupportedOperationException) {
        Files.move(from, to)
    } catch (_: FileSystemException) {
        Files.move(from, to)
    }
}

private const val KEY_SIZE = 32
