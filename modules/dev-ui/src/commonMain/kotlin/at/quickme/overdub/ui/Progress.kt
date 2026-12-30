package at.quickme.overdub.ui

import androidx.compose.animation.core.*
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.unit.*
import at.quickme.overdub.dev.*
import at.quickme.overdub.dev.DevPhase.*
import kotlin.math.*

internal val devMotion = MotionScheme.expressive()

/** Only used while the server is unreachable and there is no useful time estimate. */
enum class DevWaitTrack {
    Wave,
    Breath,
    Ticks,
}

/** One leading edge through setup, build, download, linking and the first good frame. */
internal class ReloadProgress {
    val fill = Animatable(0f).apply { updateBounds(0f, 1f) }
    val opacity = Animatable(0f)
    private var running = false
    private var fromBuild = false
    private var attempt: Long? = null

    suspend fun update(activity: DevActivity) {
        val phase = activity.phase
        if (phase.tone != Tone.Busy) {
            if (running) {
                // The edge marks the end of the attempt. The label and tone carry its outcome.
                advance(1f, devMotion.fastSpatialSpec())
                opacity.animateTo(0f, devMotion.slowEffectsSpec())
                running = false
            }
            return
        }
        val build = activity.build
        if (
            !running ||
                opacity.targetValue == 0f ||
                (build != null && attempt != null && attempt != build.id)
        ) {
            fill.snapTo(0f)
            opacity.snapTo(1f)
            fromBuild = false
            attempt = null
            running = true
        }
        when (phase) {
            CONNECTING -> {
                advance(.35f, 900)
                advance(.67f, 5500)
            }
            BUILDING -> {
                fromBuild = true
                attempt = build?.id
                val elapsed = build?.elapsedMs ?: 0L
                val expected = (build?.expectedMs ?: 2500L).coerceIn(200L, 600_000L)
                val floor =
                    when (build?.stage) {
                        BuildStage.COMPILE -> .14f
                        BuildStage.PACKAGE -> .73f
                        else -> 0f
                    }
                // A late join catches up gently. Leave room for unexpectedly long compilations.
                val ratio = (elapsed.toFloat() / expected).coerceIn(0f, 1f)
                advance(max(floor, .69f * ratio))
                advance(.69f, (expected - elapsed).coerceIn(120L, 600_000L).toInt(), LinearEasing)
                advance(.78f, (expected * 2).coerceAtLeast(2500L).toInt())
            }
            DOWNLOADING -> {
                val start = if (activity.downloadingPieces) .89f else if (fromBuild) .78f else 0f
                val end = if (activity.downloadingPieces) .94f else .89f
                val fraction = activity.fraction
                if (fraction == null) advance(end, 1800)
                else advance(start + (end - start) * fraction.coerceIn(0f, 1f))
            }
            LINKING -> {
                advance(.94f)
                advance(.96f, 800)
            }
            APPLYING -> {
                advance(.97f)
                advance(.99f, 900)
            }
            else -> Unit
        }
    }

    private suspend fun advance(
        to: Float,
        milliseconds: Int,
        easing: Easing = LinearOutSlowInEasing,
    ) = advance(to, tween(milliseconds, easing = easing))

    // Timed estimates keep their predicted duration. Measured milestones use the
    // non-overshooting effects spring so that the leading edge never retreats.
    private suspend fun advance(
        to: Float,
        spec: AnimationSpec<Float> = devMotion.fastEffectsSpec(),
    ) {
        if (to > fill.value) fill.animateTo(to, spec)
    }
}

@Composable
internal fun waitCycle(): State<Float> =
    rememberInfiniteTransition()
        .animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)))

internal fun DrawScope.drawWait(track: DevWaitTrack, ink: Color, cycle: Float) {
    val time = cycle * 2 * PI.toFloat()
    when (track) {
        DevWaitTrack.Breath -> drawRect(ink.copy(alpha = .065f - .05f * cos(time)))
        DevWaitTrack.Ticks -> {
            val step = 9.dp.toPx()
            for (i in 0..(size.width / step).toInt()) {
                val intensity = .5f + .5f * cos(time - i * .38f)
                drawLine(
                    ink.copy(alpha = .15f + intensity * .45f),
                    Offset(i * step, size.height),
                    Offset(i * step, size.height - (2 + 3 * intensity).dp.toPx()),
                    2.dp.toPx(),
                )
            }
        }
        DevWaitTrack.Wave -> {
            val path = Path()
            val step = 3.dp.toPx()
            for (i in 0..ceil(size.width / step).toInt()) {
                val x = i * step
                val y = size.height - (3f + 1.8f * sin(x / 14.dp.toPx() - time)).dp.toPx()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, ink.copy(alpha = .46f), style = Stroke(1.5.dp.toPx()))
        }
    }
}
