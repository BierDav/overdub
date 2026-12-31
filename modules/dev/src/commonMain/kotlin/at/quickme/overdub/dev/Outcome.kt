package at.quickme.overdub.dev

/**
 * Says what became of an update, see `Outcome.kt` of the command line. An older one answers nothing
 * and takes every update that it hears of again for shown.
 *
 * @param build exactly as in the question for updates
 */
internal fun outcome(build: String, update: Int, phase: DevPhase, reason: String): String {
    val name = if (phase == DevPhase.APPLIED) "shown" else phase.name.lowercase()
    val head = "result/1\n$build\n$update\n$name\n"
    val all = (head + reason).encodeToByteArray()
    if (all.size <= LONGEST) return head + reason
    // The first lines say the most. The last one may be cut in the middle of a letter.
    val start = all.decodeToString(0, LONGEST)
    val end = start.lastIndexOf('\n')
    return if (end >= head.length) start.take(end) else start.trimEnd('\uFFFD')
}

/** Bytes. Older versions of `overdub dev` hang up after 1,000. */
private const val LONGEST = 900
