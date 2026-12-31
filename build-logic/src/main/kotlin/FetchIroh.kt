import java.io.File
import java.net.URI
import java.security.DigestInputStream
import java.security.MessageDigest
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/** Fetches the official library of iroh for Swift. The one for the JVM is on Maven Central. */
@CacheableTask
abstract class FetchIroh : DefaultTask() {
    @get:Input abstract val version: Property<String>

    /** SHA-256 of the machine code. Package.swift of the release has the same one. */
    @get:Input abstract val libraryHash: Property<String>

    /** SHA-256 of the source in Swift. */
    @get:Input abstract val sourceHash: Property<String>

    @get:OutputDirectory abstract val directory: DirectoryProperty

    @get:Inject abstract val files: FileSystemOperations

    @get:Inject abstract val archives: ArchiveOperations

    @TaskAction
    fun fetch() {
        val root = directory.get().asFile
        files.delete { delete(root) }
        root.mkdirs()
        val zip = temporaryDir.resolve("IrohLib.xcframework.zip")
        load("$HOME/releases/download/v${version.get()}/${zip.name}", zip, libraryHash.get())
        files.copy {
            from(archives.zipTree(zip))
            into(root)
        }
        zip.delete()
        load(
            "$SOURCE/v${version.get()}/IrohLib/Sources/IrohLib/IrohLib.swift",
            root.resolve("IrohLib.swift"),
            sourceHash.get(),
        )
    }

    private fun load(address: String, to: File, hash: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(URI(address).toURL().openStream(), digest).use { input ->
            to.outputStream().use { input.copyTo(it) }
        }
        val found = digest.digest().joinToString("") { "%02x".format(it) }
        if (found == hash) return
        to.delete()
        throw GradleException("$address has the SHA-256 $found and not $hash")
    }

    private companion object {
        const val HOME = "https://github.com/n0-computer/iroh-ffi"
        const val SOURCE = "https://raw.githubusercontent.com/n0-computer/iroh-ffi"
    }
}
