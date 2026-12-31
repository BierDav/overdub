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
    builds
        .find { !knows(app, it) }
        ?.let {
            throw Refused(
                "Nobody has asked for updates of build $it yet, and there is none. Look for a typo, or leave it out."
            )
        }
    val others = withUpdates(app) - builds.toSet()
    if (others.isNotEmpty() && !withdrawal.leavesOthers)
        throw Refused(
            "Nothing has changed: these builds have updates, too, and would keep them. Name them as " +
                "well, or pass --leave-others.\n${others.joinToString(" ")}",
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
 * Builds on Main whose last update is not the shipped app. Also if that was taken back: the same
 * key has signed the way back.
 */
internal fun Transaction.withUpdates(app: String): List<String> =
    query(
            """SELECT f.build, f.label FROM files f JOIN rollouts r ON r.id = f.rollout
            WHERE r.app = ? AND r.track = ? AND r.feed = '' AND f.is_back = 0 ORDER BY r.number""",
            app,
            MAIN_TRACK,
        ) {
            it.getString(1) to it.getString(2)
        }
        .toMap()
        .filterValues { it != "" }
        .keys
        .sorted()

/** The last time that everybody with this [build] was sent back to the app as it was shipped. */
internal fun Transaction.end(app: String, build: String): Rollouts.File? =
    query(
            """SELECT r.*, f.name AS file, f.label AS label FROM rollouts r JOIN files f ON f.rollout = r.id
            WHERE r.app = ? AND r.track = ? AND r.state = ? AND f.build = ? AND f.is_back = 0
            AND f.label = '' ORDER BY r.number DESC LIMIT 1""",
            app,
            MAIN_TRACK,
            State.DONE.name,
            build,
            row = Rollouts::File,
        )
        .firstOrNull()
