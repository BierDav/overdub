package at.quickme.overdub.server

import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.console.State

/**
 * The app as it was shipped, for everybody at once. The key of what it ends may be stolen, so
 * nobody gets anything older after it.
 *
 * @property leavesOthers builds that it does not name keep their updates
 */
class Withdrawal(val leavesOthers: Boolean)

/** Stops if the owner has mistyped a build or forgotten one. */
internal fun Transaction.check(withdrawal: Withdrawal, app: String, builds: List<String>) {
    val unknown = builds.filter { !knows(app, it) }
    if (unknown.isNotEmpty())
        throw Refused(
            "Nothing has changed: nobody has asked for updates of these builds yet, and there are none. " +
                "Look for typos, or leave them out.\n${unknown.joinToString(" ")}"
        )
    if (withdrawal.leavesOthers) return
    val others = withUpdates(app) - builds.toSet()
    if (others.isNotEmpty())
        throw Refused(
            "Nothing has changed: these builds have updates, too, and would keep them. Name them as " +
                "well, or pass --leave-others.\n${shown(others)}",
            status = 409,
        )
}

private fun Transaction.knows(app: String, build: String) =
    count(
        """SELECT (SELECT count(*) FROM files f JOIN rollouts r ON r.id = f.rollout WHERE r.app = ? AND f.build = ?)
        + (SELECT count(*) FROM releases WHERE app = ? AND build = ?)
        + (SELECT count(*) FROM devices WHERE app = ? AND build = ?)""",
        app,
        build,
        app,
        build,
        app,
        build,
    ) > 0

/**
 * Builds on Main with something newer than their last [Withdrawal]. One of an earlier key does not
 * count: whoever has stolen that could use it to hide what they have published. Nor does the
 * shipped app as a normal rollout, which not everybody has got.
 *
 * Somebody can have made up millions of builds. So the database counts, there are not many more
 * than [MAX_BUILDS], and the first ones are those that the repository knows.
 */
internal fun Transaction.withUpdates(app: String): List<String> =
    query(
        """SELECT f.build FROM apps a JOIN rollouts r ON r.app = a.id JOIN files f ON f.rollout = r.id
            WHERE a.id = ? AND r.track = ? AND r.feed = '' AND f.is_back = 0
            AND length(f.build) = 16 AND ltrim(f.build, '0123456789abcdef') = ''
            GROUP BY f.build HAVING max(CASE WHEN $IS_CURRENT_END THEN r.number ELSE 0 END) = 0
            OR max(CASE WHEN r.place = a.key_since THEN r.number ELSE 0 END)
            > max(CASE WHEN $IS_CURRENT_END THEN r.number ELSE 0 END)
            ORDER BY CASE WHEN f.build IN (SELECT build FROM releases WHERE app = ?) THEN 0 ELSE 1 END, f.build
            LIMIT ${MAX_BUILDS + 1}""",
        app,
        MAIN_TRACK,
        State.DONE.name,
        AT_ONCE,
        State.DONE.name,
        AT_ONCE,
        app,
    ) {
        it.getString(1)
    }

private const val IS_CURRENT_END =
    "r.state = ? AND r.plan = ? AND f.label = '' AND r.place = a.key_since"

/** For people, who copy it into their command line. */
internal fun shown(builds: List<String>) =
    builds.take(MAX_BUILDS).joinToString(" ") +
        if (builds.size <= MAX_BUILDS) ""
        else
            "\nThere are even more. The first ones are those of the releases that the server has read from your repository."

private const val MAX_BUILDS = 1_000

/** Not the label itself: an earlier server has taken any length, and all devices ask for it. */
internal const val IS_SHIPPED = "CASE WHEN f.label = '' THEN 1 ELSE 0 END AS is_shipped"

/** The last [Withdrawal] of the [build]. */
internal fun Transaction.end(app: String, build: String): Rollouts.File? =
    one(
        """SELECT r.*, f.name AS file, $IS_SHIPPED FROM rollouts r JOIN files f ON f.rollout = r.id
            WHERE r.app = ? AND r.track = ? AND r.feed = '' AND r.state = ? AND r.plan = ? AND f.build = ?
            AND f.is_back = 0 AND f.label = '' ORDER BY r.place DESC, r.number DESC LIMIT 1""",
        app,
        MAIN_TRACK,
        State.DONE.name,
        AT_ONCE,
        build,
        row = Rollouts::File,
    )

/** What the device runs may have a higher number, and be of an earlier key. */
internal fun Transaction.runsOlder(app: String, report: Report, end: Row): Boolean {
    val running = report.running ?: return false
    val order =
        one(
            "SELECT place FROM rollouts WHERE app = ? AND number = ?",
            app,
            running,
        ) {
            Order(it.getLong(1), running)
        } ?: Order(end.order.place, running)
    return order < end.order
}
