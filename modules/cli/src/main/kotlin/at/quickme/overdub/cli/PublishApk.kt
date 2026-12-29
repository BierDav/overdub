package at.quickme.overdub.cli

import at.quickme.overdub.apk.ApkInfo
import at.quickme.overdub.apk.ApkRelease
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class PublishApk : CliktCommand(name = "publish-apk") {
    override fun help(context: Context) = "Publish a standalone, signed Android APK."

    private val apk by argument().path(mustExist = true, canBeDir = false)
    private val key by option("--key", help = "private key from overdub keygen").path().required()
    private val to by option("--to", help = "root of the static site").path()
    private val server by option("--server", help = "address of the app on the deployment server")
    private val channel by
        option("--channel", help = "by default main for a build with tracks, or else development")
    private val notes by option("--notes").default("")
    private val buildId by option("--build-id", help = "Overdub host ID of this APK").default("")
    private val commit by
        option("--commit", help = "of the code, for a build with tracks").default("")
    private val kept by
        option(
                "--release",
                help =
                    "folder that overdub release has written for this build, such as shared/overdub/1.4.0. With it, overdub share --live works for everybody who has the build",
            )
            .path(mustExist = true, canBeFile = false)

    override fun run() {
        if ((to == null) == (server == null)) throw UsageError("Pass either --to or --server")
        if (kept != null && server == null) throw UsageError("--release needs --server")
        val signing = SigningKey.read(key)
        // Inspect, hash and publish one snapshot even if Gradle assembles another APK.
        val snapshot = Files.createTempFile("overdub-", ".apk")
        try {
            require(Files.size(apk) in 1..ApkRelease.MAX_SIZE) { "Invalid APK size" }
            Files.copy(apk, snapshot, REPLACE_EXISTING)
            val release = inspect(snapshot.toFile())
            val signed = release.signed(signing::sign)
            val address = server
            if (address != null) {
                val shop = DeploymentServer(address)
                // Nobody misses an APK with files, but an APK without them has no live previews.
                kept?.let {
                    val (name, files) = ReleaseFiles(File("").canonicalFile).pack(it.toFile())
                    echo(shop.keepRelease(name, files))
                }
                echo(shop.publishApk(signed, snapshot))
            } else {
                publish(checkNotNull(to), release, signed, snapshot)
                echo("${release.feed}/${release.fileName} (${release.versionCode})")
            }
        } catch (e: PrintMessage) {
            throw e
        } catch (e: Exception) {
            throw PrintMessage("Cannot publish APK: ${e.message}", 1, true)
        } finally {
            Files.deleteIfExists(snapshot)
        }
    }

    private fun inspect(file: File): ApkRelease {
        val certificate = ApkInfo.certificate(file)
        val info = ApkInfo.of(file)
        require(info.isDebuggable || info.isSwitchable) {
            "A release build needs a trackKey in overdubApk, or its users could not leave a track"
        }
        val now = System.currentTimeMillis()
        return info.release(file, certificate, channel ?: info.channel, now, notes, buildId, commit)
    }

    private fun publish(root: Path, release: ApkRelease, signed: ByteArray, file: Path) {
        val dir = Files.createDirectories(root.resolve(release.feed))
        val latest = dir.resolve("latest")
        // Serialize competing CI publishers on the same filesystem.
        RandomAccessFile(dir.resolve(".publish.lock").toFile(), "rw").use { lock ->
            lock.channel.lock().use {
                if (Files.exists(latest)) {
                    val previous = ApkRelease.previous(Files.readAllBytes(latest))
                    require(previous.certificate == release.certificate) {
                        "APK signing key changed"
                    }
                    if (release.switchable)
                        require(previous.versionCode == release.versionCode) {
                            "Release builds with tracks keep their versionCode"
                        }
                    else
                        require(previous.versionCode < release.versionCode) {
                            "Increase versionCode"
                        }
                }
                atomic(dir.resolve(release.fileName)) { Files.copy(file, it, REPLACE_EXISTING) }
                atomic(latest) { Files.write(it, signed) }
            }
        }
    }

    private fun atomic(dest: Path, write: (Path) -> Unit) {
        val temp = Files.createTempFile(dest.parent, ".apk-", ".tmp")
        try {
            write(temp)
            temp.toFile().setReadable(true, false)
            Files.move(temp, dest, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
