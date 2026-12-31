package at.quickme.overdub.server

import kotlin.time.Duration.Companion.minutes

/**
 * The highest number of the [app], and the next one is at least two higher.
 *
 * Not one that is more than [MAX_AHEAD] ahead of the [time]: an APK of an earlier server can have
 * it, and nothing could follow.
 *
 * A thief can have taken the numbers after it as well. Then it is one with a gap after it, from
 * some minutes on: there is time to sign, and the clock of that computer may be ahead. It only has
 * to be higher than what the same key has signed.
 *
 * @param branch for a track, which has a key of its own that stays when the one of Main changes
 */
internal fun Transaction.lastNumber(app: String, time: Long, branch: String? = null): Long {
    val last = highest(app, time)
    if (!isFollowed(app, last)) return last
    val ours =
        if (branch != null) highest(app, time, "AND track = ?", branch)
        else
            highest(
                app,
                time,
                """AND place = (SELECT key_since FROM apps WHERE id = app)
                AND track NOT IN (SELECT name FROM tracks WHERE app = ?)""",
                app,
            )
    val start = maxOf(ours, time + 10.minutes.inWholeMilliseconds)
    if (!isFollowed(app, start)) return start
    return checkNotNull(
        one(
            """SELECT number FROM (SELECT number, lead(number) OVER (ORDER BY number) AS next
            FROM rollouts WHERE app = ? AND number >= ?) n
            WHERE next IS NULL OR next > number + 3 ORDER BY number LIMIT 1""",
            app,
            start,
        ) {
            it.getLong(1)
        }
    )
}

private fun Transaction.highest(
    app: String,
    time: Long,
    which: String = "",
    vararg values: String,
): Long =
    one(
        "SELECT max(number) FROM rollouts WHERE app = ? AND number BETWEEN 0 AND ? $which",
        app,
        time + MAX_AHEAD,
        *values,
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
