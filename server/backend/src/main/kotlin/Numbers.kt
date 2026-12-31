package at.quickme.overdub.server

import kotlin.time.Duration.Companion.minutes

/**
 * The highest number of the [app], and the next one is at least two higher.
 *
 * Not one that is more than [MAX_AHEAD] ahead of the [time]: an APK of an earlier server can have
 * it, and nothing could follow.
 *
 * A thief can have taken the numbers after it as well. Then it is one with a gap after it, from a
 * minute on, so that there is time to sign. It only has to be higher than what the current key has
 * signed.
 */
internal fun Transaction.lastNumber(app: String, time: Long): Long {
    val last = highest(app, time, "number >= 0")
    if (!isFollowed(app, last)) return last
    val ours = highest(app, time, "place = (SELECT key_since FROM apps WHERE id = app)")
    val start = maxOf(ours, time + 1.minutes.inWholeMilliseconds)
    if (!isFollowed(app, start)) return start
    return checkNotNull(
        one(
            """SELECT min(r.number) FROM rollouts r WHERE r.app = ? AND r.number >= ? AND NOT EXISTS
            (SELECT 1 FROM rollouts n WHERE n.app = r.app AND n.number BETWEEN r.number + 1 AND r.number + 3)""",
            app,
            start,
        ) {
            it.getLong(1)
        }
    )
}

private fun Transaction.highest(app: String, time: Long, which: String): Long =
    one(
        "SELECT max(number) FROM rollouts WHERE app = ? AND number <= ? AND $which",
        app,
        time + MAX_AHEAD,
    ) {
        it.getLong(1)
    } ?: 0

/** The next one has to be free with those on both sides, see [Rollouts.publish]. */
private fun Transaction.isFollowed(app: String, number: Long) =
    count(
        "SELECT count(*) FROM rollouts WHERE app = ? AND number BETWEEN ? AND ?",
        app,
        number + 1,
        number + 3,
    ) > 0
