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
import java.security.MessageDigest
import java.sql.ResultSet
import kotlin.time.Duration.Companion.days
import kotlinx.serialization.json.Json

private const val MAX_CRASHES = 20
private const val SAME_CRASH = 4
private const val POINTS = 48

/** Of signals, for each rollout. */
internal const val MAX_NAMES = 1_000

/** Of an update, such as `1.4.0`. */
internal const val MAX_LABEL = 200
private val RECENT = 30.days.inWholeMilliseconds

private const val FAR_AHEAD =
    "Nobody gets it: an earlier version of the server has taken it although its number is far " +
        "ahead. If it is not yours, somebody has your key."

/** Counted like a signal, but no signal can have this name. */
internal const val CHECK_INS = ""

/** @property place see `Database.PLACE` */
internal data class Order(val place: Long, val number: Long) : Comparable<Order> {
    override fun compareTo(other: Order) = compareValuesBy(this, other, Order::place, Order::number)
}

/** A rollout as it is in the database. */
internal class Row(r: ResultSet) {
    val id: String = r.getString("id")
    val app: String = r.getString("app")
    val title: String = r.getString("title")
    val number = r.getLong("number")

    /** The key counts before the number, as in the app. */
    val order = Order(r.getLong("place"), number)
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
    one(
        """SELECT * FROM rollouts WHERE app = ? AND track = ? AND feed = ?
        ORDER BY place DESC, number DESC LIMIT 1""",
        app,
        track,
        feed,
        row = ::Row,
    )

/** A device keeps its place in a rollout, and has another one in the next. */
internal fun includes(rollout: Row, report: Report): Boolean {
    val digest =
        MessageDigest.getInstance("SHA-256").digest("${rollout.id} ${report.device}".toByteArray())
    val place =
        ((digest[0].toInt() and 255 shl 8) or (digest[1].toInt() and 255)) * 100.0 / (1 shl 16)
    return rollout.plan.steps.take(rollout.step + 1).any { step ->
        step.groups.any { it in report.groups } || step.percent?.let { place < it } == true
    }
}

/** There is at most one, see `one_rollout_per_track`. */
internal fun Transaction.active(app: String, track: String, feed: String): Row? =
    one(
        """SELECT * FROM rollouts WHERE app = ? AND track = ? AND feed = ?
        AND state IN ('RUNNING', 'WAITING', 'PAUSED') LIMIT 1""",
        app,
        track,
        feed,
        row = ::Row,
    )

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
    one(
        "SELECT max(happened_at) FROM events WHERE rollout = ? AND what = 'resumed'",
        rollout.id,
    ) {
        it.getLong(1)
    } ?: 0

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

/** Anybody can make up names. At some point only those count that the plan looks at. */
internal fun Transaction.add(rollout: Row, hasUpdate: Boolean, signals: List<Pair<String, Int>>) {
    val isFull = count("SELECT count(*) FROM signals WHERE rollout = ?", rollout.id) >= MAX_NAMES
    val kind = if (hasUpdate) 1 else 0
    // in the same order for every device, or two of them wait for each other in PostgreSQL
    for ((name, amount) in signals.sortedBy { it.first }) {
        if (isFull && name != CHECK_INS && name !in rollout.plan.stop.signals)
            run(
                "UPDATE signals SET amount = amount + ? WHERE rollout = ? AND name = ? AND has_update = ?",
                amount,
                rollout.id,
                name,
                kind,
            )
        else
            run(
                """INSERT INTO signals (rollout, name, has_update, amount) VALUES (?, ?, ?, ?)
                ON CONFLICT (rollout, name, has_update) DO UPDATE SET amount = signals.amount + excluded.amount""",
                rollout.id,
                name,
                kind,
                amount,
            )
    }
}

/** Those that the plan looks at, and the most frequent ones of the others. */
internal fun Transaction.amounts(rollout: Row): Map<Pair<String, Boolean>, Long> {
    val names = rollout.plan.stop.signals.keys + CHECK_INS
    return query(
            """SELECT name, has_update, amount FROM signals WHERE rollout = ? ORDER BY CASE WHEN name IN
            (${names.joinToString { "?" }}) THEN 0 ELSE 1 END, amount DESC LIMIT ?""",
            rollout.id,
            *names.toTypedArray(),
            2 * names.size + MAX_NAMES,
        ) {
            (it.getString(1) to (it.getInt(2) == 1)) to it.getLong(3)
        }
        .toMap()
}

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
        reason = if (row.order.place < 0) FAR_AHEAD else row.reason,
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
                    "SELECT DISTINCT substr(label, 1, $MAX_LABEL) FROM files WHERE rollout = ? AND is_back = 1 ORDER BY 1 LIMIT 20",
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
                """SELECT build, count(*), count(failed_at) FROM offers
                WHERE rollout = ? AND running_at IS NOT NULL GROUP BY build LIMIT 1000""",
                row.id,
            ) {
                it.getString(1) to (it.getInt(2) to it.getInt(3))
            }
            .toMap()
    val builds =
        query(
            """SELECT f.build, substr(f.label, 1, $MAX_LABEL) AS label, coalesce((SELECT size FROM apks WHERE rollout = f.rollout), length(f.content)) AS size, (SELECT min(target) FROM releases WHERE app = ? AND build = f.build) AS target,
            (SELECT count(*) FROM devices d WHERE d.app = ? AND d.build = f.build AND d.seen_at > ?) AS eligible,
            (SELECT max(platform) FROM devices d WHERE d.app = ? AND d.build = f.build) AS platform
            FROM files f WHERE f.rollout = ? AND f.is_back = 0 ORDER BY 2, f.build LIMIT 1000""",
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
                offers[build]?.first ?: 0,
                offers[build]?.second ?: 0,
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
            history = history(row, time),
        )
}

/** At most [POINTS] of them, from the beginning to now or to the last change. */
private fun Transaction.history(row: Row, time: Long): List<Point> {
    val last =
        one(
            """SELECT coalesce(max(running_at), 0), coalesce(max(failed_at), 0) FROM offers
            WHERE rollout = ? AND running_at IS NOT NULL""",
            row.id,
        ) {
            maxOf(it.getLong(1), it.getLong(2))
        } ?: 0
    if (last == 0L) return emptyList()
    val end = if (row.state.isActive) time else last + 1
    val width = maxOf((end - row.createdAt) / POINTS, 1)
    // how many at each of the points, counted in the database: it can be every device there is
    fun until(column: String): List<Int> {
        val parts =
            query(
                """SELECT ($column - ? + ?) / ?, count(*) FROM offers
                WHERE rollout = ? AND running_at IS NOT NULL AND $column IS NOT NULL
                GROUP BY 1 LIMIT 1000""",
                row.createdAt,
                width - 1,
                width,
                row.id,
            ) {
                minOf(it.getInt(1), POINTS) to it.getInt(2)
            }
        return (0..POINTS).map { i -> parts.filter { it.first <= i }.sumOf { it.second } }
    }
    val ran = until("running_at")
    val failed = until("failed_at")
    return (0..POINTS).map { i ->
        Point(if (i == POINTS) end else row.createdAt + i * width, ran[i], failed[i])
    }
}
