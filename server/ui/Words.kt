package at.quickme.overdub.console

import kotlin.math.roundToInt
import kotlin.time.Clock

fun now(): Long = Clock.System.now().toEpochMilliseconds()

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR

fun span(milliseconds: Long): String =
    when {
        milliseconds < 90 * MINUTE -> "${maxOf(milliseconds / MINUTE, 1)} min"
        milliseconds < 2 * DAY -> "${(milliseconds.toDouble() / HOUR).roundToInt()} h"
        else -> "${(milliseconds.toDouble() / DAY).roundToInt()} days"
    }

fun ago(at: Long): String = (now() - at).let { if (it < MINUTE) "now" else "${span(it)} ago" }

fun count(n: Int, one: String, many: String = one + "s") = if (n == 1) "1 $one" else "$n $many"

fun Double.shown(): String = ((this * 10).roundToInt() / 10.0).toString().removeSuffix(".0")

fun Step.shown(): String = (groups + listOfNotNull(percent?.let { "$it %" })).joinToString(" + ")

/** Who gets it in this step, as a part of a sentence. */
private fun Step.who(): String =
    when {
        percent == Plan.EVERYBODY -> "everybody"
        percent == null -> groups.joinToString(" and ")
        groups.isEmpty() -> "$percent % of all devices"
        else -> groups.joinToString(", ") + " and $percent % of all devices"
    }

val Rollout.current: Step
    get() = plan.steps[step]

/** How much of the current step is over. */
fun Rollout.progress(): Float =
    if (state == State.DONE) 1f
    else if (current.hours == 0) 1f
    else ((now() - stepSince).toFloat() / (current.hours * HOUR)).coerceIn(0f, 1f)

fun Rollout.sentence(): String =
    when (state) {
        State.RUNNING -> {
            val next = plan.steps.getOrNull(step + 1)
            val left = stepSince + current.hours * HOUR - now()
            "Goes to ${current.who()}. " +
                when {
                    reason != null -> reason
                    next == null ->
                        if (left > 0) "Done in ${span(left)}, if nothing happens."
                        else "Done in a moment."
                    left > 0 ->
                        "${next.shown()} in ${span(left)}" +
                            if (next.approval) ", if you approve." else "."
                    else -> "${next.shown()} in a moment."
                }
        }
        State.WAITING ->
            "Goes to ${current.who()}. ${plan.steps.getOrNull(step + 1)?.shown().orEmpty()} needs your approval."
        State.PAUSED -> "Paused, nobody new gets it. " + reason.orEmpty()
        State.DONE -> "Everybody gets it."
        State.REPLACED -> reason ?: "A newer rollout took its place."
        State.UNDONE -> "Taken back. Devices that have it return at their next start."
    }

/** When everybody has it, at the earliest. */
fun Plan.sentence(): String {
    val hours = steps.dropLast(1).sumOf { it.hours }
    val approvals = steps.count { it.approval }
    return "Everybody gets it after " +
        (if (hours == 0) "no time" else span(hours * HOUR)) +
        " at the earliest" +
        when (approvals) {
            0 -> "."
            1 -> ", and somebody has to approve one step."
            else -> ", and somebody has to approve $approvals steps."
        }
}
