package at.quickme.overdub.server

import at.quickme.overdub.PatchError
import at.quickme.overdub.apk.ApkBase
import at.quickme.overdub.apk.ApkDelta
import at.quickme.overdub.apk.ApkInfo
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.TrackInfo
import at.quickme.overdub.apk.trackOf
import at.quickme.overdub.console.State
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.sql.ResultSet
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** @property hasMore than [commit]: the computer had changes that nobody else can see */
class Change(val branch: String, val title: String, val commit: String, val hasMore: Boolean)

/**
 * Builds of branches, next to Main. Everybody who chooses a track gets what is on it at once, so
 * there are no steps. The server signs them itself, see [Signing].
 */
class Tracks
internal constructor(
    private val db: Database,
    private val rollouts: Rollouts,
    private val signing: Signing,
    private val recent: RecentApks = RecentApks(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var cleaned = 0L

    /** @property base the APK that the body is a difference to, see [base] */
    class Difference(val base: String, val sha256: String)

    /**
     * An APK that has much in common with the next one of [branch], so that a computer does not
     * have to send all of it. Null if there is none.
     */
    suspend fun base(app: String, branch: String): ApkBase? =
        withContext(Dispatchers.IO) {
            val id = db.use {
                query(
                    """SELECT a.rollout FROM apks a JOIN rollouts r ON r.id = a.rollout WHERE r.app = ?
                        ORDER BY CASE WHEN r.track = ? THEN 0 ELSE 1 END, r.place DESC, r.number DESC LIMIT 1""",
                    app,
                    nameOf(branch),
                ) {
                    it.getString(1)
                }
            }
            id.firstOrNull()?.let { ApkBase(it, stored(app, it) { file -> ApkDelta.parts(file) }) }
        }

    private suspend fun <T> stored(app: String, id: String, use: (File) -> T): T {
        val size = db.use {
            one(
                "SELECT a.size FROM apks a JOIN rollouts r ON r.id = a.rollout WHERE r.app = ? AND a.rollout = ?",
                app,
                id,
            ) {
                it.getLong(1)
            }
        }
        val all = size ?: throw Refused("The other APK was deleted. Try again.", 409)
        val load: suspend (File) -> Unit = { file ->
            file.outputStream().use { out ->
                var index = 0
                var left = all
                while (left > 0) {
                    val bytes = rollouts.apks.chunk(id, index++)
                    out.write(bytes)
                    left -= bytes.size
                }
            }
        }
        return recent.use(id, all, load, use)
    }

    /**
     * @param token opens the keys that sign it
     * @param difference if [body] is one, and not the whole APK
     * @return the name of the track
     */
    suspend fun uploadApk(
        app: String,
        token: String,
        who: String,
        change: Change,
        body: ByteReadChannel,
        difference: Difference? = null,
    ): String =
        withContext(Dispatchers.IO) {
            val signer = signing.signer(app, token)
            val raw = Files.createTempFile("overdub-", ".apk").toFile()
            val signed = Files.createTempFile("overdub-", ".apk").toFile()
            try {
                if (difference == null) body.spool(raw)
                else {
                    // the place of the signed one is still free
                    body.spool(signed)
                    stored(app, difference.base) { base ->
                        readable {
                            signed.inputStream().use {
                                ApkDelta.read(it, base, raw, difference.sha256)
                            }
                        }
                    }
                }
                val key = mainKey(app)
                val release = readable {
                    signing.check(app, key, signer, ApkInfo.of(raw))
                    signer.apk.sign(raw, signed)
                    ApkInfo.of(signed)
                        .release(
                            signed,
                            ApkInfo.certificate(signed),
                            nameOf(change.branch),
                            1,
                            commit = change.commit,
                        )
                }
                var stored = ""
                val name =
                    publish(app, signer, who, change, release.feed) { id, number ->
                        stored = id
                        val final = release.copy(publishedAt = number)
                        val file = signer.signed(number, final.payload())
                        listOf(rollouts.checked(file, final)) to
                            {
                                storeApk(app, id, final, signed)
                            }
                    }
                recent.add(stored, signed)
                name
            } finally {
                raw.delete()
                signed.delete()
            }
        }

    /** @param payloads updates of one change for different builds, not signed */
    suspend fun uploadPatch(
        app: String,
        token: String,
        who: String,
        change: Change,
        payloads: List<ByteArray>,
    ): String {
        val signer = signing.signer(app, token)
        return publish(app, signer, who, change, "") { _, number ->
            val files = payloads.map {
                rollouts.checked(signer.signed(number, it), signer.publicKey)
            }
            // it could be the feed of an APK, and Main's would offer a file that no app takes
            if (files.distinctBy { it.build }.size != files.size)
                throw Refused("Two updates are for the same build.")
            files to {}
        }
    }

    /** The server knows the time best, and gives each number only once. */
    private suspend fun publish(
        app: String,
        signer: Signing.Signer,
        who: String,
        change: Change,
        feed: String,
        make: Transaction.(String, Long) -> Pair<List<Rollouts.Checked>, () -> Unit>,
    ): String {
        val name = nameOf(change.branch)
        val id = UUID.randomUUID().toString()
        db.use {
            run("UPDATE apps SET id = id WHERE id = ?", app)
            // the upload can take minutes, and meanwhile somebody can have replaced the keys
            if (
                count(
                    "SELECT count(*) FROM signing WHERE app = ? AND public_key = ?",
                    app,
                    signer.publicKey,
                ) == 0
            )
                throw Refused("The keys of $app are new. Build again with the new trackKey.")
            val time = now()
            if (
                track(app, name) == null &&
                    count("SELECT count(*) FROM rollouts WHERE app = ? AND track = ?", app, name) >
                        0
            )
                throw Refused("$name is already a channel of Main's APKs.")
            run(
                """INSERT INTO tracks (app, name, branch, title, commit_id, changes, machine, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (app, name) DO UPDATE SET
                title = CASE WHEN excluded.title = '' THEN tracks.title ELSE excluded.title END,
                commit_id = excluded.commit_id, changes = excluded.changes, machine = excluded.machine,
                updated_at = excluded.updated_at, ended_at = NULL""",
                app,
                name,
                change.branch.take(MAX_TEXT),
                change.title.trim().take(MAX_TEXT),
                change.commit,
                if (change.hasMore) 1 else 0,
                who,
                time,
            )
            val number = maxOf(time, lastNumber(app, time, branch = name) + 2)
            val (files, store) = make(id, number)
            run(
                """UPDATE rollouts SET state = ?, step_since = ?
                WHERE app = ? AND track = ? AND feed = ? AND state = ?""",
                State.REPLACED.name,
                time,
                app,
                name,
                feed,
                State.DONE.name,
            )
            with(rollouts) {
                add(
                    Rollouts.New(
                        id,
                        app,
                        name,
                        feed,
                        change.title.ifBlank { change.branch },
                        number,
                        State.DONE,
                        AT_ONCE,
                        who,
                    ),
                    time,
                    files,
                )
                log(id, who, "published")
            }
            store()
        }
        return name
    }

    /** Only shown to people, so that they find the pull request that they know. */
    suspend fun name(app: String, branch: String, pull: Int, title: String): String {
        val name = nameOf(branch)
        if (pull <= 0) throw Refused("That is no number of a pull request.")
        val changed = db.use {
            run(
                """UPDATE tracks SET pull = ?, title = CASE WHEN ? = '' THEN title ELSE ? END
                WHERE app = ? AND name = ?""",
                pull,
                title.trim(),
                title.trim().take(MAX_TEXT),
                app,
                name,
            )
        }
        if (changed == 0) throw Refused("There is no track for $branch.", NOT_FOUND)
        return name
    }

    /** @return false if there is none, or it has ended before */
    suspend fun end(app: String, branch: String): Boolean = db.use {
        run(
            "UPDATE tracks SET ended_at = ? WHERE app = ? AND name = ? AND ended_at IS NULL",
            now(),
            app,
            nameOf(branch),
        ) > 0
    }

    /**
     * Main and the tracks that go on. With a [name] only that one, also if it has ended.
     *
     * @param build whose updates to look for, empty for none
     */
    suspend fun all(app: String, build: String = "", name: String = ""): List<TrackInfo> = db.use {
        if (count("SELECT count(*) FROM apps WHERE id = ?", app) == 0)
            throw Refused("There is no app $app.", NOT_FOUND)
        val feed =
            one("SELECT package FROM signing WHERE app = ?", app) { it.getString(1) }
                ?.let { "apk/$it" }
        val found =
            query(
                """SELECT * FROM tracks WHERE app = ? AND (name = ? OR ? = '' AND ended_at IS NULL)
                    ORDER BY updated_at DESC LIMIT 100""",
                app,
                name,
                name,
                row = ::info,
            )
        val main = if (name.isEmpty() || name == MAIN_TRACK) listOf(MAIN) else emptyList()
        val updates = updatesOf(build)
        (main + found).map { track ->
            val apk = feed?.let { current(app, "$it/${track.name}") }?.second
            track.copy(
                updatedAt = if (track.isMain) apk?.publishedAt ?: 0 else track.updatedAt,
                apk = apk,
                patch = updates?.let { patch(app, track.name, build, it) },
            )
        }
    }

    /** The newest update that everybody gets. */
    private fun Transaction.patch(app: String, track: String, build: String, updates: Updates) =
        updates
            .ask { tables ->
                query(
                    """SELECT r.* FROM $tables AND f.is_back = 0
                AND r.app = ? AND r.track = ? AND r.feed = '' AND r.state IN ($OPEN)
                AND r.place >= 0 ORDER BY r.place DESC, r.number DESC LIMIT 2""",
                    build,
                    app,
                    track,
                    row = ::Row,
                )
            }
            .firstOrNull { it.isForAll }
            ?.number

    /** For whoever has no app that could ask by itself. */
    suspend fun mainApk(app: String): Pair<String, Long>? = db.use {
        one("SELECT package FROM signing WHERE app = ?", app) { it.getString(1) }
            ?.let { current(app, "apk/$it/$MAIN_TRACK") }
            ?.let { (rollout, apk) -> rollout to apk.size }
    }

    /** The name and the package of an app, for the pages behind its links. */
    internal suspend fun app(id: String): Pair<String, String>? = db.use {
        one(
            "SELECT a.name, s.package FROM apps a JOIN signing s ON s.app = a.id WHERE a.id = ?",
            id,
        ) {
            it.getString(1) to it.getString(2)
        }
    }

    /** Which apps may open the links of this server: package and certificate. */
    internal suspend fun links(): List<Pair<String, String>> = db.use {
        query("SELECT DISTINCT package, certificate FROM signing ORDER BY package LIMIT 1000") {
            it.getString(1) to it.getString(2)
        }
    }

    /** The newest APK that everybody gets. Only one can be on its way to more devices. */
    private fun Transaction.current(app: String, feed: String): Pair<String, TrackInfo.Apk>? =
        query(
                """SELECT r.*, a.size AS size, f.label AS label FROM rollouts r
                JOIN apks a ON a.rollout = r.id JOIN files f ON f.rollout = r.id
                WHERE r.app = ? AND r.feed = ? AND r.state IN ($OPEN) AND r.place >= 0
                ORDER BY r.place DESC, r.number DESC LIMIT 2""",
                app,
                feed,
            ) {
                val rollout = Row(it)
                val apk = TrackInfo.Apk(rollout.number, it.getLong("size"), it.getString("label"))
                (rollout.id to apk).takeIf { rollout.isForAll }
            }
            .firstNotNullOfOrNull { it }

    /**
     * Ends what was forgotten, and deletes files that nobody needs any more. The rollouts stay.
     * Whoever is loading one of them at that moment gets an incomplete file, and refuses it.
     */
    suspend fun cleanUp() {
        val time = now()
        if (time < cleaned + 5.minutes.inWholeMilliseconds) return
        cleaned = time
        db.use {
            run(
                "UPDATE tracks SET ended_at = ? WHERE ended_at IS NULL AND updated_at < ?",
                time,
                time - FORGOTTEN,
            )
        }
        // each in a transaction of its own, so that nobody waits for all of them
        do {
            val deleted = db.use {
                (oldFiles(time) + oldMainApks()).onEach { id ->
                    run("DELETE FROM apks WHERE rollout = ?", id)
                    run("DELETE FROM files WHERE rollout = ?", id)
                }
            }
            recent.forget(deleted)
        } while (deleted.isNotEmpty())
    }

    private fun Transaction.oldFiles(time: Long): List<String> = readOnce {
        query(
            """SELECT r.id FROM rollouts r JOIN tracks t ON t.app = r.app AND t.name = r.track
            WHERE EXISTS (SELECT 1 FROM files f WHERE f.rollout = r.id)
            AND (t.ended_at < ? OR r.state = ? AND r.step_since < ?) LIMIT $BATCH""",
            time - ENDED,
            State.REPLACED.name,
            time - REPLACED,
        ) {
            it.getString(1)
        }
    }

    /**
     * All but the last two of each channel, and the last one that is done: until the next one is,
     * whoever is not in it yet gets that one, also from the page that installs Main.
     *
     * CROSS JOIN tells SQLite to begin with the APKs. From the rollouts, it would compare every
     * update of a thief with all others, and nobody else has the database meanwhile.
     */
    private fun Transaction.oldMainApks(): List<String> =
        query(
            """SELECT r.id FROM apks a CROSS JOIN rollouts r
            WHERE r.id = a.rollout AND NOT EXISTS (SELECT 1 FROM tracks t WHERE t.app = r.app AND t.name = r.track)
            AND EXISTS (SELECT 1 FROM rollouts n JOIN apks b ON b.rollout = n.id
                WHERE n.app = r.app AND n.track = r.track AND n.feed = r.feed AND (n.place, n.number) > (r.place, r.number)
                ORDER BY n.place, n.number LIMIT 1 OFFSET 1)
            AND (r.state <> ? OR EXISTS (SELECT 1 FROM rollouts n JOIN apks b ON b.rollout = n.id
                WHERE n.app = r.app AND n.track = r.track AND n.feed = r.feed AND (n.place, n.number) > (r.place, r.number)
                AND n.state = ?)) LIMIT $BATCH""",
            State.DONE.name,
            State.DONE.name,
        ) {
            it.getString(1)
        }

    private suspend fun mainKey(app: String): String =
        db.use {
            one("SELECT public_key FROM apps WHERE id = ?", app) { it.getString(1) }
        } ?: throw Refused("There is no app $app.", NOT_FOUND)

    private fun nameOf(branch: String): String {
        if (branch.isBlank()) throw Refused("The name of the branch is missing.")
        val name = trackOf(branch.trim())
        if (name == MAIN_TRACK) throw Refused("Main gets its builds with `overdub publish-apk`.")
        return name
    }

    private fun info(row: ResultSet) =
        TrackInfo(
            name = row.getString("name"),
            title = row.getString("title").ifEmpty { row.getString("branch") },
            pull = row.longOrNull("pull")?.toInt(),
            commit = row.getString("commit_id"),
            changes = row.getInt("changes") == 1,
            machine = row.getString("machine"),
            updatedAt = row.getLong("updated_at"),
            endedAt = row.longOrNull("ended_at"),
        )

    private suspend fun ByteReadChannel.spool(file: File) {
        file.outputStream().use { out ->
            val buffer = ByteArray(PIECE)
            var size = 0L
            while (true) {
                val n = readAvailable(buffer)
                if (n < 0) break
                size += n
                if (size > ApkRelease.MAX_SIZE) throw Refused("The APK is too large.", 413)
                out.write(buffer, 0, n)
            }
        }
    }

    /** Whatever is wrong with the file is the mistake of whoever sent it. */
    private fun <T> readable(action: () -> T): T =
        try {
            action()
        } catch (e: IOException) {
            throw Refused("That is no complete APK: ${e.message}", cause = e)
        } catch (e: IllegalArgumentException) {
            throw Refused(e.message ?: "That is no standalone APK.", cause = e)
        } catch (e: PatchError) {
            throw Refused(e.message.orEmpty(), cause = e)
        }

    private companion object {
        const val NOT_FOUND = 404
        const val MAX_TEXT = 120
        const val PIECE = 64 * 1024
        const val BATCH = 100
        val OPEN = "'${State.DONE}', '${State.RUNNING}'"
        val REPLACED = 1.hours.inWholeMilliseconds
        val ENDED = 24.hours.inWholeMilliseconds
        val FORGOTTEN = 14.days.inWholeMilliseconds
        val MAIN = TrackInfo(MAIN_TRACK, title = "Main")
    }
}

/** Null if there is no such track of a branch. */
internal fun Transaction.ended(app: String, name: String): Boolean? =
    one("SELECT ended_at FROM tracks WHERE app = ? AND name = ?", app, name) {
        it.longOrNull("ended_at") != null
    }

internal fun Transaction.track(app: String, name: String): String? =
    one("SELECT name FROM tracks WHERE app = ? AND name = ?", app, name) { it.getString(1) }
