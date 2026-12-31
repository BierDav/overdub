package at.quickme.overdub.server

import at.quickme.overdub.Overdub
import at.quickme.overdub.PatchError
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Rollout
import at.quickme.overdub.console.Seen
import at.quickme.overdub.console.State
import at.quickme.overdub.console.Step
import java.security.MessageDigest
import java.sql.ResultSet
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.json.Json

/** How far a number may be ahead: one day, for time zones that somebody has set wrong. */
internal const val MAX_AHEAD = 24L * 60 * 60 * 1000

/** For what does not wait for others to try it first. */
internal val AT_ONCE = Json.encodeToString(Plan(listOf(Step(Plan.EVERYBODY, hours = 0))))

/** Something the caller did wrong, with a message for people. */
class Refused(message: String, val status: Int = 400, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Decides which device gets which update, and when a rollout goes on or stops.
 *
 * A track of an app has at most one rollout of updates and one of its APK that are not finished.
 * Devices that are not yet in it keep getting the one before. Everybody is on the track `main`. For
 * the others see [Tracks]: they have no steps, so their rollouts are done from the beginning.
 */
class Rollouts(private val db: Database, private val now: () -> Long = System::currentTimeMillis) {
    private class Offer(val order: Order, val failed: Boolean)

    /** What a device has said the last time, and when its signals began to count. */
    private class Before(val number: Long, val since: Long)

    /** @property isEnd nobody gets anything older after this one, see [Withdrawal] */
    internal class File(val name: String, val rollout: Row, val isEnd: Boolean) {
        constructor(
            row: ResultSet
        ) : this(
            row.getString("file"),
            Row(row),
            row.getInt("is_shipped") == 1 &&
                row.getString("state") == State.DONE.name &&
                row.getString("plan") == AT_ONCE,
        )
    }

    internal val apks = Apks(db)
    internal val releases = KeptReleases(db, now)
    internal val downloads = Downloads()

    suspend fun isHealthy(): Boolean = db.answers()

    // ---- devices

    /**
     * @param track where updates for [build] come from. The feed of an APK already contains it.
     * @return the name of the file for this device, or nothing. Null if there is no such app.
     */
    suspend fun checkIn(
        app: String,
        build: String,
        report: Report,
        track: String = MAIN_TRACK,
    ): String? = db.use {
        if (count("SELECT count(*) FROM apps WHERE id = ?", app) == 0) return@use null
        val time = now()
        val isApk = build.startsWith("apk/")
        val ended = ended(app, if (isApk) build.substringAfterLast('/') else track)
        if (track != MAIN_TRACK || ended != null) {
            // It counts for no plan. As a device of the same build it would only change the numbers
            // of a rollout on Main.
            note(app, report, time)
            val files = offered(app, track, build)
            // after the end, only whoever runs the last one still hears of it
            val open = files.filter { ended == false || it.rollout.number == report.running }
            return@use offer(open, build, report, time)
        }
        val before =
            one(
                "SELECT number, measured_at FROM devices WHERE app = ? AND id = ? AND build = ?",
                app,
                report.device,
                build,
            ) {
                Before(it.getLong(1), it.getLong(2))
            }
        val isLong = before != null && time - before.since >= 10.minutes.inWholeMilliseconds
        val goesOn = before != null && before.number == (report.running ?: 0L) && !isLong
        run(
            """INSERT INTO devices (app, id, build, platform, number, seen_at, measured_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (app, id) DO UPDATE SET build = excluded.build, platform = excluded.platform,
            number = excluded.number, seen_at = excluded.seen_at, measured_at = excluded.measured_at""",
            app,
            report.device,
            build,
            report.platform,
            report.running ?: 0L,
            time,
            if (goesOn) before.since else time,
        )
        note(app, report, time)
        // First, so that nobody has to read what is older: it can be very much.
        val end = if (isApk) null else end(app, build)
        val rollouts = offered(app, MAIN_TRACK, build, end?.rollout?.order)
        // It has to go back before it gets anything newer: a later update may crash, and then the
        // app returns to this one, and refuses the way back because its number is too small.
        // One that arrives after we have asked for it comes with the next check.
        // A withdrawal goes first: who signed the way back may be the reason for it.
        if (end != null && runsOlder(app, report, end.rollout))
            return@use offer(listOf(end), build, report, time)
        one(
                "SELECT * FROM rollouts WHERE app = ? AND number = ? AND state = ?",
                app,
                report.running ?: 0L,
                State.UNDONE.name,
                row = ::Row,
            )
            ?.let {
                return@use back(it, build)
            }
        if (isLong) rollouts.firstOrNull()?.let { count(it.rollout, report, before) }
        offer(rollouts, build, report, time)
    }

    /** The newest first. An APK has its track in the name of its [build]. */
    private fun Transaction.offered(
        app: String,
        track: String,
        build: String,
        since: Order? = null,
    ): List<File> {
        val isApk = build.startsWith("apk/")
        return query(
            """SELECT r.*, f.name AS file, $IS_SHIPPED FROM rollouts r JOIN files f ON f.rollout = r.id
            WHERE r.app = ? AND r.track = ? AND r.feed = ? AND f.build = ? AND f.is_back = 0
            AND (r.place, r.number) >= (?, ?) ORDER BY r.place DESC, r.number DESC LIMIT 20""",
            app,
            if (isApk) build.substringAfterLast('/') else track,
            if (isApk) build else "",
            build,
            since?.place ?: 0,
            since?.number ?: 0,
            row = ::File,
        )
    }

    private fun Transaction.offer(
        rollouts: List<File>,
        build: String,
        report: Report,
        time: Long,
    ): String {
        val lane = rollouts.firstOrNull()?.rollout ?: return ""
        // what is older than all of these changes nothing, and it can be very much
        val since = rollouts.minOf { it.rollout.order }
        val offers =
            query(
                    """SELECT o.rollout, r.place, r.number, o.failed_at FROM offers o JOIN rollouts r ON r.id = o.rollout
                WHERE o.device = ? AND o.build = ? AND r.app = ? AND r.track = ? AND r.feed = ?
                AND (r.place, r.number) >= (?, ?)
                ORDER BY r.place DESC, r.number DESC LIMIT 100""",
                    report.device,
                    build,
                    lane.app,
                    lane.track,
                    lane.feed,
                    since.place,
                    since.number,
                ) {
                    it.getString("rollout") to
                        Offer(
                            Order(it.getLong("place"), it.getLong("number")),
                            it.longOrNull("failed_at") != null,
                        )
                }
                .toMap()
        val newest = offers.values.maxOfOrNull { it.order }
        for (file in rollouts) {
            val rollout = file.rollout
            val had = offers[rollout.id]
            // It went back by itself, or knows something newer: it would only refuse this one. But
            // it may not have loaded the newer one, and an end has to arrive.
            val isRefused =
                had?.failed == true || had == null && newest != null && rollout.order < newest
            if (isRefused && !file.isEnd) continue
            // it may have loaded it for its next start
            if (had != null && rollout.state == State.UNDONE) return back(rollout, build)
            val runs = had != null && report.running == rollout.number
            val gets =
                when (rollout.state) {
                    State.RUNNING,
                    State.WAITING -> had != null || includes(rollout, report)
                    State.DONE -> true
                    // whoever has it asks again and again, and should not load it each time
                    State.PAUSED,
                    State.REPLACED -> runs
                    State.UNDONE -> false
                }
            if (!gets) continue
            if (had == null)
                run(
                    // a new version from the store keeps its ID, but begins again
                    """INSERT INTO offers (rollout, device, build, offered_at) VALUES (?, ?, ?, ?)
                    ON CONFLICT (rollout, device) DO UPDATE SET build = excluded.build,
                    offered_at = excluded.offered_at, running_at = NULL, worked_at = NULL, failed_at = NULL""",
                    rollout.id,
                    report.device,
                    build,
                    time,
                )
            return file.name
        }
        return ""
    }

    private fun Transaction.back(rollout: Row, build: String): String =
        one(
                "SELECT name FROM files WHERE rollout = ? AND build = ? AND is_back = 1",
                rollout.id,
                build,
            ) {
                it.getString(1)
            }
            .orEmpty()

    /** Writes down what the device says about the updates that it was offered. */
    private fun Transaction.note(app: String, report: Report, time: Long) {
        fun set(column: String, number: Long) =
            run(
                """UPDATE offers SET $column = ? WHERE device = ? AND $column IS NULL
            AND rollout = (SELECT id FROM rollouts WHERE app = ? AND number = ?)""",
                time,
                report.device,
                app,
                number,
            )
        if (report.running != null) {
            set("running_at", report.running)
            if (report.worked) set("worked_at", report.running)
        }
        if (report.failed != null) {
            set("running_at", report.failed)
            if (set("failed_at", report.failed) > 0)
                one(
                        "SELECT * FROM rollouts WHERE app = ? AND number = ?",
                        app,
                        report.failed,
                        row = ::Row,
                    )
                    ?.let { check(it) }
        }
        val crash = report.crash ?: return
        val known =
            count(
                """SELECT count(*) FROM crashes c JOIN rollouts r ON r.id = c.rollout
                WHERE r.app = ? AND r.number = ?""",
                app,
                crash.update,
            )
        if (known >= MAX_CRASH_REPORTS) return
        run(
            """INSERT INTO crashes (rollout, device, trace, crashed_at)
            SELECT r.id, ?, ?, ? FROM rollouts r JOIN offers o ON o.rollout = r.id AND o.device = ?
            WHERE r.app = ? AND r.number = ?
            ON CONFLICT (rollout, device) DO UPDATE SET trace = excluded.trace, crashed_at = excluded.crashed_at""",
            report.device,
            crash.trace.take(MAX_TRACE),
            time,
            report.device,
            app,
            crash.update,
        )
    }

    /**
     * Signals with and without the update. A check-in tells about the time since the one before, so
     * that has to be a part of the rollout: a device that was away for a week brings the signals of
     * a week, and nothing counts during a pause. And it has to go to a share of all: the members of
     * a group differ from others in more than the update.
     *
     * Many apps check in twice in the first seconds, above all with an update that has just
     * started. That is no time to compare, so neither the check-in nor its signals count. Of an app
     * that asks every minute, one check-in in ten minutes counts.
     */
    private fun Transaction.count(rollout: Row, report: Report, before: Before) {
        val isMeasured = rollout.state == State.RUNNING || rollout.state == State.WAITING
        if (!isMeasured || rollout.current.percent == null) return
        if (before.since < maxOf(rollout.createdAt, resumedAt(rollout))) return
        val signals =
            report.signals.filter { (it.update ?: 0) == before.number }.map { it.name to it.amount }
        add(rollout, before.number == rollout.number, signals + (CHECK_INS to 1))
    }

    /** @return false if there is no such file */
    suspend fun send(
        app: String,
        build: String,
        name: String,
        action: suspend (ByteArray) -> Unit,
    ): Boolean {
        suspend fun <T> read(what: String, value: (ResultSet) -> T): T? = db.use {
            one(
                """SELECT $what FROM files f JOIN rollouts r ON r.id = f.rollout
            WHERE r.app = ? AND f.build = ? AND f.name = ?""",
                app,
                build,
                name,
                row = value,
            )
        }
        val size = read("length(f.content)") { it.getLong(1) } ?: return false
        val load = suspend {
            read("f.content") { it.getBytes(1) } ?: throw Refused("It was deleted.", NOT_FOUND)
        }
        downloads.use(name, size, load, action)
        return true
    }

    // ---- publishing

    /** The highest number of the [app]. The next one has to be higher, whatever the time is. */
    suspend fun last(app: String): Long = db.use { lastNumber(app) }

    /**
     * Not one that is further ahead than [checkTime] allows: an APK of an earlier server can have
     * it, and nothing could follow.
     */
    internal fun Transaction.lastNumber(app: String): Long =
        checkNotNull(
            one(
                "SELECT max(number) FROM rollouts WHERE app = ? AND number BETWEEN 0 AND ?",
                app,
                now() + MAX_AHEAD,
            ) {
                it.getLong(1)
            }
        )

    /** The builds of the [app] whose updates a [Withdrawal] has left. */
    suspend fun withUpdates(app: String): List<String> = db.use { withUpdates(app) }

    /**
     * One change: a signed update for every build, and the files that take them back.
     *
     * @param withdrawal if everybody gets it at once. It can only be the app as it was shipped.
     */
    suspend fun publish(
        app: String,
        title: String,
        files: List<ByteArray>,
        who: String,
        apk: java.io.File? = null,
        withdrawal: Withdrawal? = null,
    ): Rollout {
        val id = UUID.randomUUID().toString()
        val time = now()
        db.use {
            // so that a second one waits here until this one is done, also with PostgreSQL
            run("UPDATE apps SET id = id WHERE id = ?", app)
            val (key, plan, place) =
                one("SELECT public_key, plan, key_since FROM apps WHERE id = ?", app) {
                    Triple(it.getString(1), it.getString(2), it.getLong(3))
                } ?: throw Refused("There is no app $app.", NOT_FOUND)
            val release = apk?.let { verifiedApk(files.single(), key) }
            val signed =
                if (release == null) files.map { checked(it, key) }
                else listOf(checked(files.single(), release))
            val number = numberOf(signed, withdrawal != null)
            if (withdrawal != null) check(withdrawal, app, signed.map { it.build })
            val feed = release?.feed.orEmpty()
            val track = release?.channel ?: MAIN_TRACK
            if (track(app, track) != null)
                throw Refused("The track $track belongs to a branch. Use another channel.")
            val newest = newest(app, track, feed)
            if (feed != "" && newest == null) checkFeeds(app)
            // the number is also how a device says what it runs, so no other track may have it
            val taken =
                count(
                    "SELECT count(*) FROM rollouts WHERE app = ? AND number BETWEEN ? AND ?",
                    app,
                    number - 1,
                    number + 1,
                )
            if (taken > 0 || newest != null && newest.order >= Order(place, number))
                throw Refused("There is a newer rollout already. Sign the update again.")
            // not only the newest: one of an earlier key ends as well
            val before =
                active(app, track, feed)
                    ?.let {
                        // it may have to stop since the last look, and is not done then
                        check(locked(it.id))
                        row(it.id)
                    }
                    ?.takeIf { it.state.isActive }
            if (before != null) {
                // everybody was to have it, only too few devices have told so: a small app
                val isDone =
                    before.state == State.RUNNING &&
                        before.step == before.plan.steps.lastIndex &&
                        isOver(before)
                move(before, if (isDone) State.DONE else State.REPLACED, null)
                log(before.id, who, if (isDone) "done" else "replaced by “$title”")
                untell(before.id)
            }
            add(
                if (withdrawal != null)
                    New(id, app, track, feed, title, number, State.DONE, AT_ONCE, who)
                else New(id, app, track, feed, title, number, State.RUNNING, plan, who),
                time,
                signed,
            )
            if (release != null) storeApk(app, id, release, checkNotNull(apk))
            log(id, who, "published")
            // nobody gets it before that, so it is not the same as waiting for the next step
            if (withdrawal == null && Json.decodeFromString<Plan>(plan).steps.first().approval) {
                val reason = "The first step needs your approval."
                val rollout = row(id)
                move(rollout, State.PAUSED, reason)
                tell(rollout, Messages.WAITING, reason, time)
            }
        }
        return checkNotNull(rollout(id))
    }

    /** What is needed to begin a rollout, see [Row] for what it becomes. */
    internal class New(
        val id: String,
        val app: String,
        val track: String,
        val feed: String,
        val title: String,
        val number: Long,
        val state: State,
        val plan: String,
        val who: String,
    )

    internal fun Transaction.add(rollout: New, time: Long, files: List<Checked>) {
        run(
            """INSERT INTO rollouts (id, app, track, feed, title, number, state, step, step_since, plan, created_by, created_at, key_since)
            VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, (SELECT key_since FROM apps WHERE id = ?))""",
            rollout.id,
            rollout.app,
            rollout.track,
            rollout.feed,
            rollout.title.trim().take(MAX_TITLE).ifEmpty { "Update" },
            rollout.number,
            rollout.state.name,
            time,
            rollout.plan,
            rollout.who,
            time,
            rollout.app,
        )
        for (file in files) run(
            "INSERT INTO files (name, rollout, build, label, is_back, content) VALUES (?, ?, ?, ?, ?, ?)",
            nameOf(file.content),
            rollout.id,
            file.build,
            file.label,
            if (file.isBack) 1 else 0,
            file.content,
        )
    }

    /**
     * What is needed of a [SignedUpdate], which has a copy of nearly all of [content].
     *
     * @property label empty for the app as it was shipped
     */
    internal class Checked(
        val content: ByteArray,
        val number: Long,
        val order: Long,
        val isBack: Boolean,
        val build: String,
        val label: String,
    )

    internal fun checked(file: ByteArray, release: ApkRelease): Checked {
        checkTime(release.publishedAt)
        return Checked(
            file,
            release.publishedAt,
            release.publishedAt,
            false,
            release.feed,
            "${release.versionName} (${release.versionCode})",
        )
    }

    /** Apps take only higher numbers, so nothing could follow until that time has come. */
    private fun checkTime(number: Long) {
        if (number > now() + MAX_AHEAD)
            throw Refused("The clock of the computer that signed this update is ahead.")
    }

    internal fun checked(file: ByteArray, key: String): Checked =
        try {
            if (key.isBlank())
                throw Refused("Enter the public key of the app first, in its settings.")
            val update = SignedUpdate.of(file)
            // unlike isFrom, it refuses what no app would take: a number with an unknown flag
            if (update.signerIn(listOf(key)) < 0)
                throw Refused(
                    "The update is not signed with the key of this app. If it is your backup key, " +
                        "first enter its public key in the settings of the app."
                )
            checkTime(update.order)
            val (build, name) = Overdub.describe(update.payload)
            // people copy it from a message into their command line
            if (!Git.BUILD.matches(build)) throw Refused("Invalid build.")
            // whoever signs it can call it anything, also nothing
            val label =
                if (update.payload.contentEquals(Overdub.nothing(build))) ""
                else name.ifBlank { "without a name" }.take(MAX_LABEL)
            Checked(file, update.number, update.order, update.isBack, build, label)
        } catch (e: PatchError) {
            throw Refused(e.message.orEmpty(), cause = e)
        }

    private fun nameOf(content: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(content).toHexString().take(NAME) + ".ovd"

    // ---- the procedure

    /** Looks at all rollouts that run. Call it every now and then. */
    suspend fun tick() {
        db.use { forget() }
        // updates first: there may be many channels of APKs
        for (isApk in listOf(0, 1)) {
            var last = ""
            do {
                val ids = db.use {
                    query(
                        """SELECT id FROM rollouts WHERE state IN (?, ?) AND id > ?
                        AND CASE WHEN feed = '' THEN 0 ELSE 1 END = ? ORDER BY id LIMIT $BATCH""",
                        State.RUNNING.name,
                        State.WAITING.name,
                        last,
                        isApk,
                    ) {
                        it.getString(1)
                    }
                }
                // each in a transaction of its own, or a withdrawal would wait for all of them
                for (id in ids) db.use { look(id) }
                last = ids.lastOrNull().orEmpty()
            } while (ids.isNotEmpty())
        }
    }

    private fun Transaction.look(id: String) {
        // its app may be gone by now
        if (run("UPDATE rollouts SET id = id WHERE id = ?", id) == 0) return
        val rollout = row(id)
        if (check(rollout) || rollout.state != State.RUNNING || !isOver(rollout)) return
        val devices = devices(rollout)
        val enough = rollout.plan.stop.devices
        if (devices < enough) {
            // also at the end: when it is done, nothing pauses it any more
            val what =
                if (rollout.step < rollout.plan.steps.lastIndex) "The next step waits"
                else "It stays under watch"
            val reason =
                "$what until $enough devices have run it, now $devices. You can also go on by hand."
            run("UPDATE rollouts SET reason = ? WHERE id = ?", reason, rollout.id)
        } else next(rollout, null)
    }

    private fun isOver(rollout: Row) =
        now() >= rollout.stepSince + rollout.current.hours.hours.inWholeMilliseconds

    /** Once a day: devices that have not been there for half a year. */
    private fun Transaction.forget() {
        if (now() < forgotten + 1.days.inWholeMilliseconds) return
        forgotten = now()
        run("DELETE FROM devices WHERE seen_at < ?", now() - 180.days.inWholeMilliseconds)
    }

    private var forgotten = 0L

    /** @return true if the rollout had to stop */
    private fun Transaction.check(rollout: Row): Boolean {
        if (rollout.state != State.RUNNING && rollout.state != State.WAITING) return false
        val reason = tooManyFailures(rollout) ?: strangeSignal(rollout) ?: return false
        if (move(rollout, State.PAUSED, reason)) {
            log(rollout.id, null, "paused: $reason")
            untell(rollout.id) // it may wait for approval, and that is not the point any more
            tell(rollout, Messages.PAUSED, reason, now())
        }
        return true
    }

    private fun Transaction.tooManyFailures(rollout: Row): String? {
        val failed = failed(rollout)
        val percent = failed * 100.0 / maxOf(devices(rollout), 1)
        return if (failed < MIN_FAILED || percent <= rollout.plan.stop.failed) null
        else "$failed devices went back, ${percent.shown()} % of those that ran it."
    }

    private fun Transaction.strangeSignal(rollout: Row): String? {
        val enough = maxOf(rollout.plan.stop.devices, 1)
        if (devices(rollout) < enough || others(rollout) < enough) return null
        val amounts = amounts(rollout)
        for (signal in signals(rollout)) {
            val limit = signal.limit ?: continue
            val all = listOf(true, false).sumOf { amounts[signal.name to it] ?: 0 }
            // null is not measured yet, which is not the same as never
            val with = signal.with ?: continue
            val without = signal.without ?: continue
            if (all < MIN_SIGNALS) continue
            if (without == 0.0 && limit >= 1)
                return "“${signal.name}” comes only with the update, and never without it."
            val factor = with / without
            if (if (limit >= 1) factor > limit else factor < limit)
                return "“${signal.name}” comes ${factor.shown()} times as often with the update. The limit is ${limit.shown()}."
        }
        return null
    }

    private fun Transaction.next(rollout: Row, who: String?) {
        if (rollout.step == rollout.plan.steps.lastIndex) {
            if (move(rollout, State.DONE, null)) log(rollout.id, who, "done")
            else if (who != null) throw Refused(MOVED_ON, CONFLICT)
            return
        }
        val step = rollout.plan.steps[rollout.step + 1]
        // whoever continues by hand has allowed it
        if (step.approval && who == null) return wait(rollout)
        val changed =
            run(
                "UPDATE rollouts SET step = ?, step_since = ?, state = ?, reason = NULL WHERE id = ? AND step = ? AND state = ?",
                rollout.step + 1,
                now(),
                State.RUNNING.name,
                rollout.id,
                rollout.step,
                rollout.state.name,
            )
        if (changed > 0) log(rollout.id, who, "went on to ${step.shown()}")
        else if (who != null) throw Refused(MOVED_ON, CONFLICT)
    }

    private fun Transaction.wait(rollout: Row) {
        val reason = "The next step needs your approval."
        if (move(rollout, State.WAITING, reason)) {
            log(rollout.id, null, "waits for approval")
            tell(rollout, Messages.WAITING, reason, now())
        }
    }

    /**
     * What people do with a rollout.
     *
     * @param seen what was on the screen of somebody who wants to resume it or to go on. The timer
     *   or somebody else may have been faster.
     */
    suspend fun act(id: String, action: String, who: String, seen: Seen? = null): Rollout {
        db.use {
            // nobody publishes in the meantime: only the newest one can be taken back
            run("UPDATE apps SET id = id WHERE id = (SELECT app FROM rollouts WHERE id = ?)", id)
            val rollout = locked(id)
            fun must(vararg states: State) {
                if (rollout.state !in states)
                    throw Refused(
                        "That is not possible any more: the rollout is ${rollout.state.name.lowercase()}.",
                        CONFLICT,
                    )
            }
            fun mustBeSeen() {
                if (seen != Seen(rollout.step, rollout.plan, rollout.stepSince))
                    throw Refused(MOVED_ON, CONFLICT)
            }
            fun become(state: State, reason: String?, what: String) {
                if (!move(rollout, state, reason)) throw Refused(MOVED_ON, CONFLICT)
                log(id, who, what)
            }
            untell(id)
            when (action) {
                "pause" -> {
                    must(State.RUNNING, State.WAITING)
                    become(State.PAUSED, "Paused by $who.", "paused")
                }
                "resume" -> {
                    must(State.PAUSED)
                    mustBeSeen()
                    // what stopped it is known, so only new failures count from here on
                    run("UPDATE rollouts SET step_since = ? WHERE id = ?", now(), id)
                    run("DELETE FROM signals WHERE rollout = ?", id)
                    become(State.RUNNING, null, "resumed")
                }
                "continue" -> {
                    must(State.RUNNING, State.WAITING)
                    mustBeSeen()
                    next(rollout, who)
                }
                "undo" -> {
                    must(State.RUNNING, State.WAITING, State.PAUSED, State.DONE)
                    if (!isNewest(rollout))
                        throw Refused("Only the newest rollout can be taken back.", CONFLICT)
                    if (
                        count("SELECT count(*) FROM files WHERE rollout = ? AND is_back = 1", id) ==
                            0
                    )
                        throw Refused(
                            "It was published with --no-undo. Publish an earlier version instead.",
                            CONFLICT,
                        )
                    become(State.UNDONE, null, "taken back")
                }
                else -> throw Refused("There is no action $action.", NOT_FOUND)
            }
        }
        return checkNotNull(rollout(id))
    }

    suspend fun plan(id: String, plan: Plan, who: String): Rollout {
        plan.problem()?.let { throw Refused(it) }
        db.use {
            val rollout = locked(id)
            if (!rollout.state.isActive) throw Refused("The rollout is over.", CONFLICT)
            val kept = rollout.step + 1
            if (
                plan.steps.take(kept).map { it.percent to it.groups } !=
                    rollout.plan.steps.take(kept).map { it.percent to it.groups }
            )
                throw Refused("Steps that have begun cannot reach other devices.", CONFLICT)
            run("UPDATE rollouts SET plan = ? WHERE id = ?", Json.encodeToString(plan), id)
            log(id, who, "changed the plan")
        }
        return checkNotNull(rollout(id))
    }

    /** Nobody else changes it until this transaction is over. PostgreSQL would let them. */
    private fun Transaction.locked(id: String): Row {
        run("UPDATE rollouts SET id = id WHERE id = ?", id)
        return row(id)
    }

    private fun Transaction.row(id: String) =
        one("SELECT * FROM rollouts WHERE id = ?", id, row = ::Row)
            ?: throw Refused("There is no such rollout.", NOT_FOUND)

    /** Only from the state that was read: two servers or two people may do it at the same time. */
    private fun Transaction.move(rollout: Row, to: State, reason: String?): Boolean =
        run(
            "UPDATE rollouts SET state = ?, reason = ? WHERE id = ? AND state = ?",
            to.name,
            reason,
            rollout.id,
            rollout.state.name,
        ) > 0

    internal fun Transaction.log(rollout: String, who: String?, what: String) =
        run(
            "INSERT INTO events (rollout, happened_at, who, what) VALUES (?, ?, ?, ?)",
            rollout,
            now(),
            who,
            what,
        )

    suspend fun rollout(id: String): Rollout? = db.use {
        one("SELECT * FROM rollouts WHERE id = ?", id, row = ::Row)?.let {
            details(it, now())
        }
    }

    /**
     * Without those of the [Tracks] of branches. At the end are those that nobody gets, see
     * `Database.PLACE`, however many there are before them: the owner has to see them.
     */
    suspend fun all(app: String): List<Rollout> = db.use {
        fun some(which: String, limit: Int) =
            query(
                """SELECT * FROM rollouts WHERE app = ? AND $which
                AND track NOT IN (SELECT name FROM tracks WHERE app = ?)
                ORDER BY place DESC, number DESC LIMIT $limit""",
                app,
                app,
                row = ::Row,
            )
        (some("place >= 0", 50) + some("place < 0", 10)).map { summary(it, now()) }
    }

    companion object {
        private const val NOT_FOUND = 404
        private const val CONFLICT = 409
        private const val MIN_FAILED = 3
        private const val MIN_SIGNALS = 20
        private const val MAX_CRASH_REPORTS = 1_000
        private const val MOVED_ON = "The rollout has changed in the meantime. Look at it again."

        private const val MAX_TRACE = 6_000
        private const val MAX_TITLE = 120
        private const val BATCH = 500
        private const val NAME = 32
    }
}

/** The one number of all that belongs to a rollout. */
private fun numberOf(files: List<Rollouts.Checked>, isWithdrawal: Boolean): Long {
    val (backs, updates) = files.partition { it.isBack }
    val number =
        updates.map { it.number }.distinct().singleOrNull()
            ?: throw Refused("A rollout needs updates that were signed together.")
    if (isWithdrawal && files.any { it.isBack || it.label != "" })
        throw Refused("Only the app as it was shipped can go to everybody at once.")
    val builds = updates.map { it.build }
    if (builds.size != builds.toSet().size) throw Refused("Two updates are for the same build.")
    if (backs.any { it.build !in builds || it.order <= number })
        throw Refused("A file to go back does not belong to these updates.")
    // none at all is --no-undo
    if (backs.isNotEmpty() && backs.map { it.build }.sorted() != builds.sorted())
        throw Refused("Every update needs one file to go back, or none of them has one.")
    return number
}

private fun Double.shown() = "%.1f".format(java.util.Locale.ROOT, this).removeSuffix(".0")

private fun Step.shown() = (listOfNotNull(percent?.let { "$it %" }) + groups).joinToString(" and ")
