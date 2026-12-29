package at.quickme.overdub.android

import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.copyApk
import at.quickme.overdub.dev.downloadDevApk
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Static sites and iroh return a signed descriptor. Only the rollout server asks for a report. */
internal class Feed(private val client: Client, track: String) {
    private val preview = client.server.startsWith("overdub://dev/")
    private val feed = client.feed(track)
    private val base = "${client.server}/$feed"

    init {
        val uri = URI(client.server)
        require(
            preview ||
                (uri.scheme == "https" || (uri.scheme == "http" && uri.host == "127.0.0.1")) &&
                    uri.host != null &&
                    uri.userInfo == null &&
                    uri.fragment == null &&
                    uri.query == null
        ) {
            "Use HTTPS or a trusted overdub://dev/ link for APK updates"
        }
    }

    suspend fun latest(report: () -> String): ByteArray? {
        if (preview) {
            val out = ByteArrayOutputStream()
            downloadDevApk(
                client.server,
                "$feed/latest",
                ApkRelease.MAX_METADATA.toLong(),
                out,
            )
            return out.toByteArray().takeIf { it.isNotEmpty() }
        }
        val latest = get("latest") { it?.metadata() } ?: return null
        if (!latest.contentEquals("check-in 1".encodeToByteArray())) return latest
        val name = get("check-in", report()) { requireNotNull(it).metadata().decodeToString() }
        if (name.isEmpty()) return null
        require(Regex("[0-9a-f]{32}\\.ovd").matches(name))
        return get(name) { requireNotNull(it).metadata() }
    }

    suspend fun download(folder: File, release: ApkRelease, progress: (Long) -> Unit): File {
        val dest = File(folder, release.fileName)
        if (
            dest.isFile &&
                dest.length() == release.size &&
                ApkRelease.digest(dest) == release.sha256
        )
            return dest
        val temp = File.createTempFile("update-", ".part", folder)
        try {
            if (preview) {
                temp.outputStream().use {
                    downloadDevApk(
                        client.server,
                        "${release.feed}/${release.fileName}",
                        release.size,
                        it,
                        progress,
                    )
                }
            } else {
                get(release.fileName) { requireNotNull(it).copyApk(temp, release.size, progress) }
            }
            release.checkFile(temp)
            Files.move(temp.toPath(), dest.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            return dest
        } finally {
            temp.delete()
        }
    }

    private fun <T> get(name: String, post: String? = null, read: (InputStream?) -> T): T {
        val url = URI("$base/$name").toURL()
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            if (post != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(post.encodeToByteArray()) }
            }
            if (connection.responseCode == 404 && name == "latest") return read(null)
            check(connection.responseCode == 200) {
                "APK server returned ${connection.responseCode}"
            }
            return connection.inputStream.use(read)
        } finally {
            connection.disconnect()
        }
    }

    private fun InputStream.metadata(): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val size = read(buffer)
            if (size == -1) return out.toByteArray()
            require(out.size() + size <= ApkRelease.MAX_METADATA) { "Oversized APK metadata" }
            out.write(buffer, 0, size)
        }
    }
}
