package at.quickme.overdub.apk

import at.quickme.overdub.SignedUpdate
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val appId = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
private val track = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,62}")
private val hash = Regex("[0-9a-f]{64}")
private val migration = Regex("[0-9a-f]{16}|[a-z][a-z0-9-]{0,39}=[0-9]{1,18}")
private const val FORMAT = "Overdub APK 1\n"

/** The track that everybody is on. */
const val MAIN_TRACK = "main"

internal fun isTrack(name: String) = track.matches(name)

/**
 * Whether a build with these [ApkRelease.migrations] can read data on which all of [ran] have run:
 * it knows each hash, and has each `name=version` or a later one.
 */
fun Set<String>.canRead(ran: Set<String>): Boolean {
    val versions = filter { '=' in it }.associate { it.substringBefore('=') to versionOf(it) }
    return ran.all {
        it in this || '=' in it && versionOf(it) <= (versions[it.substringBefore('=')] ?: -1)
    }
}

private fun versionOf(entry: String) = entry.substringAfter('=').toLong()

/**
 * The name of the track for a Git branch. What a name cannot contain becomes `-`, and then a hash
 * keeps `a/b` and `a-b` apart.
 */
fun trackOf(branch: String): String {
    if (track.matches(branch)) return branch
    val words = branch.replace(Regex("[^A-Za-z0-9_]+"), "-").trim('-', '_')
    val digest = MessageDigest.getInstance("SHA-256").digest(branch.encodeToByteArray())
    return "${words.take(48).ifEmpty { "track" }}-${digest.toHexString().take(8)}"
}

fun apkFeed(applicationId: String, channel: String): String {
    require(applicationId.length <= 255 && appId.matches(applicationId)) {
        "Invalid application ID"
    }
    require(track.matches(channel)) { "Invalid APK channel" }
    return "apk/$applicationId/$channel"
}

/**
 * Signed metadata for one standalone APK. No URL or installation options come from a preview.
 *
 * Fields that keep their default are not written, so older clients still read what is for them.
 *
 * @property switchable a release build that shares one [versionCode] with all others on the tracks
 *   of the app. Android takes an equal one, so [publishedAt] decides which is newer.
 * @property migrations hashes of the database migrations that this build knows, and `name=version`
 *   of data whose format only has a version, see [canRead]
 */
@Serializable
data class ApkRelease(
    val applicationId: String,
    val channel: String,
    val versionCode: Long,
    val versionName: String,
    val minSdk: Int,
    val size: Long,
    val sha256: String,
    val certificate: String,
    val publishedAt: Long,
    val notes: String = "",
    val buildId: String = "",
    val abis: Set<String> = emptySet(),
    val switchable: Boolean = false,
    val migrations: Set<String> = emptySet(),
    val commit: String = "",
) {
    init {
        apkFeed(applicationId, channel)
        require(versionCode > 0 && minSdk > 0 && size in 1..MAX_SIZE)
        require(sha256.matches(hash) && certificate.matches(hash))
        require(publishedAt in 1 until SignedUpdate.BACK)
        require(notes.length <= 4096 && versionName.length <= 256 && buildId.length <= 128)
        require(commit.length <= 64 && migrations.all { it.matches(migration) })
    }

    val feed
        get() = apkFeed(applicationId, channel)

    val fileName
        get() = "$sha256.apk"

    fun payload() = (FORMAT + Json.encodeToString(this)).encodeToByteArray()

    fun signed(sign: (ByteArray) -> ByteArray): ByteArray {
        val body = payload()
        val signature = sign(SignedUpdate.signedPart(publishedAt, body))
        return SignedUpdate(signature, publishedAt, body).toByteArray().also {
            require(it.size <= MAX_METADATA)
        }
    }

    fun checkTarget(
        id: String,
        track: String,
        installed: Long,
        signer: String,
        sdk: Int,
        supported: List<String>,
    ) {
        require(applicationId == id && channel == track) { "Different APK feed" }
        require(certificate == signer) { "Different APK signing certificate" }
        // with a higher one there would be no way back to the other tracks, see [switchable]
        require(if (switchable) versionCode == installed else versionCode > installed) {
            "APK is not an upgrade"
        }
        require(sdk >= minSdk && (abis.isEmpty() || supported.any { it in abis })) {
            "Incompatible device"
        }
    }

    fun checkFile(file: File) {
        require(file.length() == size && digest(file) == sha256) { "Incomplete or damaged APK" }
    }

    companion object {
        const val MAX_METADATA = 64 * 1024
        const val MAX_SIZE = 512L * 1024 * 1024

        fun verify(bytes: ByteArray, publicKey: String): ApkRelease {
            require(bytes.size <= MAX_METADATA)
            val signed = SignedUpdate.of(bytes)
            require(signed.isFrom(publicKey)) { "APK metadata signature failed" }
            return decode(signed)
        }

        /** For comparing the version before replacing a local publisher's own file. */
        fun previous(bytes: ByteArray) = decode(SignedUpdate.of(bytes))

        private fun decode(signed: SignedUpdate): ApkRelease {
            val text = signed.payload.decodeToString(throwOnInvalidSequence = true)
            require(text.startsWith(FORMAT)) { "Unknown APK metadata format" }
            val release = Json.decodeFromString<ApkRelease>(text.removePrefix(FORMAT))
            require(signed.number == release.publishedAt)
            return release
        }

        fun digest(file: File): String =
            file.inputStream().use { input ->
                val md = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    md.update(buffer, 0, n)
                }
                md.digest().toHexString()
            }
    }
}

/** Enforce the signed size even for a chunked response with no Content-Length. */
fun InputStream.copyApk(file: File, size: Long, progress: (Long) -> Unit = {}) {
    require(size in 1..ApkRelease.MAX_SIZE)
    file.outputStream().use { out ->
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = read(buffer)
            if (n < 0) break
            total += n
            require(total <= size) { "APK exceeds signed size" }
            out.write(buffer, 0, n)
            progress(total)
        }
        require(total == size) { "Incomplete APK" }
    }
}
