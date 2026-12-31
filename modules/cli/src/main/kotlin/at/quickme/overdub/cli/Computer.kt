package at.quickme.overdub.cli

import at.quickme.overdub.apk.OverdubLink
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.readText

/**
 * This computer, as phones know it. Every checkout has a key of its own, and a phone should not
 * have to trust each of them anew.
 */
internal object Computer {
    fun link(
        checkout: String,
        name: String,
        folder: Path = Path.of(System.getProperty("user.home"), ".config", "overdub"),
    ): OverdubLink.Dev {
        val file = folder.resolve("computer.key")
        if (!Files.exists(file)) {
            Files.createDirectories(folder)
            val pair = newKeyPair()
            // the public half is a line above the PEM, because Java cannot calculate it
            val key = SigningKey(pair.private)
            val text = key.publicKey + "\n" + key.pem
            try {
                writePrivately(file, text)
            } catch (_: FileAlreadyExistsException) {
                // another `overdub dev` was faster
            }
        }
        val point = Base64.getDecoder().decode(file.readText().lines().first())
        return OverdubLink.dev(checkout, name, point, SigningKey.read(file)::sign)
    }
}
