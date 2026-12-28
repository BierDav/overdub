package at.quickme.overdub.server

import at.quickme.overdub.console.BuildResult
import at.quickme.overdub.console.Crash
import at.quickme.overdub.console.Event
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Point
import at.quickme.overdub.console.Rollout
import at.quickme.overdub.console.Signal
import at.quickme.overdub.console.State
import at.quickme.overdub.console.Step
import java.sql.ResultSet
import kotlin.time.Duration.Companion.days
import kotlinx.serialization.json.Json

private const val MAX_CRASHES = 20
private const val SAME_CRASH = 4
private const val POINTS = 48
private val RECENT = 30.days.inWholeMilliseconds

/** Counted like a signal, but no signal can have this name. */
internal const val CHECK_INS = ""

/** A rollout as it is in the database. */
internal class Row(r: ResultSet) {
    val id: String = r.getString("id")
    val app: String = r.getString("app")
    val title: String = r.getString("title")
    val number = r.getLong("number")
    val state = State.valueOf(r.getString("state"))
    val step = r.getInt("step")
    val stepSince = r.getLong("step_since")
    val plan: Plan = Json.decodeFromString(r.getString("plan"))
    val reason: String? = r.getString("reason")
    val createdBy: String = r.getString("created_by")
    val createdAt = r.getLong("created_at")
    val track: String = r.getString("track")

    /** Of an APK, see `apkFeed`. Empty for updates, which go to a track next to its APK. */
    val feed: String = r.getString("feed")
    val current: Step
        get() = plan.steps[step]

    /** Also while it is still on its way to the last of them. */
    val isForAll: Boolean
        get() = state == State.DONE || state == State.RUNNING && current.percent == Plan.EVERYBODY
}

/** Only the one of the same track: others go on next to it. */
internal fun Transaction.newest(app: String, track: String, feed: String): Row? =
    query(
            "SELECT * FROM rollouts WHERE app = ? AND track = ? AND feed = ? ORDER BY number DESC LIMIT 1",
            app,
            track,
            feed,
            row = ::Row,
        )
        .firstOrNull()

internal fun Transaction.isNewest(row: Row) = newest(row.app, row.track, row.feed)?.id == row.id

internal fun Transaction.eligible(rollout: Row, time: Long) =
    count(
        """SELECT count(*) FROM devices WHERE app = ? AND seen_at > ?
    AND build IN (SELECT build FROM files WHERE rollout = ?)""",
        rollout.app,
        time - RECENT,
        rollout.id,
    )

internal fun Transaction.devices(rollout: Row) =
    count(
        "SELECT count(*) FROM offers WHERE rollout = ? AND running_at IS NOT NULL",
        rollout.id,
    )

internal fun Transaction.failed(rollout: Row) =
    count(
        "SELECT count(*) FROM offers WHERE rollout = ? AND failed_at > ?",
        // after somebody has resumed it, the old ones are known
        rollout.id,
        resumedAt(rollout),
    )

internal fun Transaction.resumedAt(rollout: Row): Long =
    query(
            "SELECT max(happened_at) FROM events WHERE rollout = ? AND what = 'resumed'",
            rollout.id,
        ) {
            it.getLong(1)
        }
        .firstOrNull() ?: 0

/** Devices of the same builds that were there since it began and do not have it. */
internal fun Transaction.others(rollout: Row) =
    count(
        """SELECT count(*) FROM devices WHERE app = ? AND seen_at > ? AND number <> ?
    AND build IN (SELECT build FROM files WHERE rollout = ?)""",
        rollout.app,
        rollout.createdAt,
        rollout.number,
        rollout.id,
    )

internal fun Transaction.amounts(rollout: Row): Map<Pair<String, Boolean>, Long> =
    query("SELECT name, has_update, amount FROM signals WHERE rollout = ?", rollout.id) {
            (it.getString(1) to (it.getInt(2) == 1)) to it.getLong(3)
        }
        .toMap()

internal fun Transaction.signals(rollout: Row): List<Signal> {
    val amounts = amounts(rollout)
    fun rate(name: String, hasUpdate: Boolean) =
        amounts[CHECK_INS to hasUpdate]?.let { (amounts[name to hasUpdate] ?: 0) * 1.0 / it }
    val limits = rollout.plan.stop.signals
    return (amounts.keys.mapTo(HashSet()) { it.first } + limits.keys - CHECK_INS).sorted().map {
        Signal(it, rate(it, true), rate(it, false), limits[it])
    }
}

internal fun Transaction.summary(row: Row, time: Long) =
    Rollout(
        id = row.id,
        app = row.app,
        title = row.title,
        state = row.state,
        plan = row.plan,
        step = row.step,
        stepSince = row.stepSince,
        createdAt = row.createdAt,
        createdBy = row.createdBy,
        reason = row.reason,
        track = row.track,
        eligible = eligible(row, time),
        devices = devices(row),
        worked =
            count(
                "SELECT count(*) FROM offers WHERE rollout = ? AND worked_at IS NOT NULL AND failed_at IS NULL",
                row.id,
            ),
        failed =
            count(
                "SELECT count(*) FROM offers WHERE rollout = ? AND failed_at IS NOT NULL",
                row.id,
            ),
        undo =
            query(
                    "SELECT DISTINCT label FROM files WHERE rollout = ? AND is_back = 1 ORDER BY label",
                    row.id,
                ) {
                    it.getString(1)
                }
                .takeIf {
                    it.isNotEmpty() && isNewest(row) && row.state != State.UNDONE
                }
                ?.joinToString(),
    )

internal fun Transaction.details(row: Row, time: Long): Rollout {
    val offers =
        query(
            "SELECT build, running_at, failed_at FROM offers WHERE rollout = ? AND running_at IS NOT NULL",
            row.id,
        ) {
            Triple(it.getString(1), it.getLong(2), it.longOrNull("failed_at"))
        }
    val builds =
        query(
            """SELECT f.build, f.label, coalesce((SELECT size FROM apks WHERE rollout = f.rollout), length(f.content)) AS size, (SELECT min(target) FROM releases WHERE app = ? AND build = f.build) AS target,
            (SELECT count(*) FROM devices d WHERE d.app = ? AND d.build = f.build AND d.seen_at > ?) AS eligible,
            (SELECT max(platform) FROM devices d WHERE d.app = ? AND d.build = f.build) AS platform
            FROM files f WHERE f.rollout = ? AND f.is_back = 0 ORDER BY f.label, f.build""",
            row.app,
            row.app,
            time - RECENT,
            row.app,
            row.id,
        ) { r ->
            val build = r.getString("build")
            BuildResult(
                build,
                r.getString("label"),
                r.getString("target") ?: r.getString("platform"),
                r.getInt("size"),
                r.getInt("eligible"),
                offers.count { it.first == build },
                offers.count { it.first == build && it.third != null },
            )
        }
    return summary(row, time)
        .copy(
            builds = builds,
            crashes =
                query(
                        "SELECT trace, crashed_at FROM crashes WHERE rollout = ? ORDER BY crashed_at DESC LIMIT 1000",
                        row.id,
                    ) {
                        it.getString(1) to it.getLong(2)
                    }
                    .groupBy { (trace, _) -> trace.lines().take(SAME_CRASH).joinToString("\n") }
                    .map { (_, same) ->
                        Crash(same.first().first, same.size, same.maxOf { it.second })
                    }
                    .sortedByDescending { it.devices }
                    .take(MAX_CRASHES),
            signals = signals(row),
            undelivered = undelivered(row.id),
            events =
                query(
                    "SELECT happened_at, who, what FROM events WHERE rollout = ? ORDER BY happened_at DESC LIMIT 100",
                    row.id,
                ) {
                    Event(it.getLong(1), it.getString(2), it.getString(3))
                },
            history = history(row, time, offers.map { it.second }, offers.mapNotNull { it.third }),
        )
}

/** At most [POINTS] of them, from the beginning to now or to the last change. */
private fun history(row: Row, time: Long, ran: List<Long>, failed: List<Long>): List<Point> {
    if (ran.isEmpty()) return emptyList()
    val end = if (row.state.isActive) time else maxOf(ran.max(), failed.maxOrNull() ?: 0) + 1
    val width = maxOf((end - row.createdAt) / POINTS, 1)
    return (0..POINTS).map { i ->
        val at = if (i == POINTS) end else row.createdAt + i * width
        Point(at, ran.count { it <= at }, failed.count { it <= at })
    }
}
