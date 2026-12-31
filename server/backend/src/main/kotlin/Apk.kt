package at.quickme.overdub.server

import at.quickme.overdub.PatchError
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.apkFeed
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.exhausted
import io.ktor.utils.io.readFully
import io.ktor.utils.io.readInt
import java.io.EOFException
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Spool before locking the app. A slow publisher must not hold a database connection. */
internal suspend fun Rollouts.uploadApk(app: String, who: String, body: ByteReadChannel) =
    withContext(Dispatchers.IO) {
        val temp = Files.createTempFile("overdub-", ".apk").toFile()
        try {
            val size = body.readInt()
            if (size !in 1..ApkRelease.MAX_METADATA) throw Refused("Invalid APK metadata size.")
            val bytes = arriving(body, size)
            val release = apks.verify(app, bytes)
            temp.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var left = release.size
                while (left > 0) {
                    val n = minOf(left, buffer.size.toLong()).toInt()
                    body.readFully(buffer, 0, n)
                    out.write(buffer, 0, n)
                    left -= n
                }
            }
            if (!body.exhausted() || ApkRelease.digest(temp) != release.sha256)
                throw Refused("Damaged APK.")
            publish(
                app,
                "${release.applicationId} ${release.versionName} (${release.channel})",
                listOf(bytes),
                who,
                temp,
            )
        } catch (e: EOFException) {
            throw Refused("Incomplete APK.", cause = e)
        } finally {
            temp.delete()
        }
    }

internal fun verifiedApk(bytes: ByteArray, key: String): ApkRelease =
    try {
        ApkRelease.verify(bytes, key)
    } catch (e: PatchError) {
        throw Refused("Invalid APK signature.", cause = e)
    } catch (e: IllegalArgumentException) {
        throw Refused("Invalid APK metadata.", cause = e)
    }

/** Short transactions on download. Keep only a single chunk in memory per device. */
internal class Apks(private val db: Database) {
    private val transfers = kotlinx.coroutines.sync.Semaphore(16)

    suspend fun download(action: suspend () -> Unit) {
        if (!transfers.tryAcquire()) throw Refused("Too many APK downloads. Try again.", 503)
        try {
            action()
        } finally {
            transfers.release()
        }
    }

    suspend fun verify(app: String, bytes: ByteArray): ApkRelease = db.use {
        val key =
            one("SELECT public_key FROM apps WHERE id = ?", app) { it.getString(1) }
                ?: throw Refused("No such app.", 404)
        verifiedApk(bytes, key)
    }

    suspend fun find(app: String, feed: String, name: String) = db.use {
        one(
            """SELECT a.rollout, a.size FROM apks a JOIN rollouts r ON r.id=a.rollout
            JOIN files f ON f.rollout=r.id WHERE r.app=? AND f.build=? AND a.name=? LIMIT 1""",
            app,
            feed,
            name,
        ) {
            it.getString(1) to it.getLong(2)
        }
    }

    suspend fun chunk(id: String, index: Int) = db.use {
        one("SELECT content FROM apk_parts WHERE rollout=? AND part=?", id, index) {
            it.getBytes(1)
        } ?: throw Refused("APK was deleted.", 404)
    }
}

/** The versionCode and the certificate. */
internal fun Transaction.newestApk(app: String, feed: String): Pair<Long, String>? =
    one(
        """SELECT a.version_code, a.certificate FROM apks a JOIN rollouts r ON r.id=a.rollout
        WHERE r.app=? AND r.feed=? AND r.place>=0 ORDER BY r.place DESC, r.number DESC LIMIT 1""",
        app,
        feed,
    ) {
        it.getLong(1) to it.getString(2)
    }

/** For the APKs of branches there are tracks. */
private const val MAX_FEEDS = 100

/** Only those of the current key count, so whoever has stolen the last one cannot fill it. */
internal fun Transaction.checkFeeds(app: String) {
    val feeds =
        count(
            """SELECT count(DISTINCT r.feed) FROM rollouts r JOIN apps a ON a.id = r.app
            WHERE r.app = ? AND r.feed <> '' AND r.place = a.key_since
            AND r.track NOT IN (SELECT name FROM tracks WHERE app = ?)""",
            app,
            app,
        )
    if (feeds >= MAX_FEEDS)
        throw Refused(
            "$app has $feeds channels of APKs already. Use one of them, or tracks for branches."
        )
}

/** Main and the tracks have to stay builds of one app, or Android refuses the way between them. */
private fun Transaction.checkTracks(app: String, release: ApkRelease) {
    val (id, code, certificate) =
        one("SELECT package, version_code, certificate FROM signing WHERE app = ?", app) {
            Triple(it.getString(1), it.getLong(2), it.getString(3))
        } ?: return
    if (!release.switchable && release.feed != apkFeed(id, MAIN_TRACK)) return
    if (!release.switchable) throw Refused("Main needs a release build with the trackKey.")
    if (release.applicationId != id) throw Refused("The tracks of $app are for $id.")
    if (release.versionCode != code)
        throw Refused("Release builds with tracks keep the versionCode $code.")
    if (release.certificate != certificate)
        throw Refused("The APK needs the signer that the tracks have, see `overdub track setup`.")
}

internal fun Transaction.storeApk(app: String, id: String, release: ApkRelease, file: File) {
    checkTracks(app, release)
    val previous = newestApk(app, release.feed)
    if (previous != null && previous.second != release.certificate)
        throw Refused("The APK needs the same signer as the one before.")
    if (release.switchable) {
        // with a higher one, whoever has it could not return to any other track
        if (previous != null && previous.first != release.versionCode)
            throw Refused("Release builds with tracks keep the versionCode ${previous.first}.")
    } else if (previous != null && previous.first >= release.versionCode)
        throw Refused("The APK needs a higher versionCode.")
    run(
        "INSERT INTO apks (rollout, name, size, version_code, certificate) VALUES (?, ?, ?, ?, ?)",
        id,
        release.fileName,
        release.size,
        release.versionCode,
        release.certificate,
    )
    file.inputStream().use { input ->
        var index = 0
        while (true) {
            val chunk = input.readNBytes(1024 * 1024)
            if (chunk.isEmpty()) break
            run(
                "INSERT INTO apk_parts (rollout, part, content) VALUES (?, ?, ?)",
                id,
                index++,
                chunk,
            )
        }
    }
}
