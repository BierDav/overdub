package at.quickme.overdub.cli

import at.quickme.overdub.apk.ApkRelease
import com.android.apksig.ApkVerifier
import com.android.apksig.apk.ApkUtils
import com.android.apksig.internal.apk.AndroidBinXmlParser
import com.android.apksig.util.DataSources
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
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.ZipFile

internal class PublishApk : CliktCommand(name = "publish-apk") {
    override fun help(context: Context) = "Publish a standalone, signed Android development APK."

    private val apk by argument().path(mustExist = true, canBeDir = false)
    private val key by option("--key", help = "private key from overdub keygen").path().required()
    private val to by option("--to", help = "root of the static site").path()
    private val server by option("--server", help = "address of the app on the deployment server")
    private val channel by option("--channel").default("development")
    private val notes by option("--notes").default("")
    private val buildId by option("--build-id", help = "Overdub host ID of this APK").default("")

    override fun run() {
        if ((to == null) == (server == null)) throw UsageError("Pass either --to or --server")
        val signing = SigningKey.read(key)
        // Inspect, hash and publish one snapshot even if Gradle assembles another APK.
        val snapshot = Files.createTempFile("overdub-", ".apk")
        try {
            require(Files.size(apk) in 1..ApkRelease.MAX_SIZE) { "Invalid APK size" }
            Files.copy(apk, snapshot, REPLACE_EXISTING)
            val release = inspect(snapshot.toFile())
            val signed = release.signed(signing::sign)
            val address = server
            if (address != null) echo(DeploymentServer(address).publishApk(signed, snapshot))
            else {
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
        val result = ApkVerifier.Builder(file).build().verify()
        require(result.isVerified) { "Invalid APK signature: ${result.errors}" }
        val signer = result.signerCertificates.singleOrNull() ?: error("Expected one APK signer")
        val manifest =
            RandomAccessFile(file, "r").use {
                ApkUtils.getAndroidManifest(DataSources.asDataSource(it))
            }
        require(ApkUtils.getDebuggableFromBinaryAndroidManifest(manifest.duplicate())) {
            "Only debuggable APKs can be published"
        }
        val code = ApkUtils.getLongVersionCodeFromBinaryAndroidManifest(manifest.duplicate())
        val abis =
            ZipFile(file).use { zip ->
                zip.entries()
                    .asSequence()
                    .map { it.name }
                    .filter { it.startsWith("lib/") && it.endsWith(".so") }
                    .map { it.split('/')[1] }
                    .toSortedSet()
            }
        return ApkRelease(
            ApkUtils.getPackageNameFromBinaryAndroidManifest(manifest.duplicate()),
            channel,
            code,
            versionName(manifest.duplicate()) ?: code.toString(),
            ApkUtils.getMinSdkVersionFromBinaryAndroidManifest(manifest.duplicate()),
            file.length(),
            ApkRelease.digest(file),
            MessageDigest.getInstance("SHA-256").digest(signer.encoded).toHexString(),
            System.currentTimeMillis(),
            notes,
            buildId,
            abis,
        )
    }

    private fun versionName(manifest: ByteBuffer): String? {
        val xml = AndroidBinXmlParser(manifest)
        var name: String? = null
        while (xml.next() != AndroidBinXmlParser.EVENT_END_DOCUMENT) {
            if (xml.eventType != AndroidBinXmlParser.EVENT_START_ELEMENT) continue
            require(xml.name != "uses-split") { "Requires split APKs" }
            for (i in 0 until xml.attributeCount) when (xml.getAttributeName(i)) {
                "split",
                "requiredSplitTypes" -> error("Publish a standalone APK")
                "isSplitRequired" ->
                    require(!xml.getAttributeBooleanValue(i)) { "Requires split APKs" }
                "versionName" ->
                    if (xml.getAttributeValueType(i) == AndroidBinXmlParser.VALUE_TYPE_STRING)
                        name = xml.getAttributeStringValue(i)
            }
        }
        return name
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
                    require(previous.versionCode < release.versionCode) { "Increase versionCode" }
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
