package at.quickme.overdub.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import at.quickme.overdub.dev.DevPhase
import at.quickme.overdub.dev.DevPhase.*
import kotlin.math.*

private const val QUARTER = 90f

/** Upper-right gaps share the Live tile's quadrant. Distances use the 64-unit logo grid. */
private enum class Pose(
    val opening: Float,
    val distance: Float,
    val side: Float,
    val turn: Float = 0f,
    val round: Float = 0f,
    val axis: Float = -45f,
) {
    Live(0f, 16f * sqrt(2f), 32f),
    Rest(QUARTER, 32.5f, 12f),
    Seek(QUARTER, 28f, 15f, round = 1f),
    Assemble(QUARTER, 24f, 18f, turn = 45f),
    Receive(110f, 22f, 17f, round = 1f, axis = -90f),
    Link(72f, 0f, 16f, round = 1f, axis = -90f),
    Apply(0f, 0f, 15f, turn = 45f),
    Held(0f, 0f, 19f),
    Open(QUARTER, 31f, 16f),
    Broken(QUARTER, 31f, 17f, turn = 45f),
    Restored(QUARTER, 28f, 16f),
}

private val DevPhase.pose
    get() =
        when (this) {
            OFF,
            WAITING -> Pose.Rest
            CONNECTING -> Pose.Seek
            BUILDING -> Pose.Assemble
            DOWNLOADING -> Pose.Receive
            LINKING -> Pose.Link
            APPLYING -> Pose.Apply
            PAUSED -> Pose.Held
            DISCONNECTED,
            NEEDS_BUILD -> Pose.Open
            BUILD_FAILED,
            REFUSED,
            CRASHED,
            UNAVAILABLE -> Pose.Broken
            RESTORED,
            BASE_RESTORED -> Pose.Restored
            LIVE,
            APPLIED,
            RESTARTED -> Pose.Live
        }

// Identical springs keep the geometry in step and carry velocity across interruptions.
@Composable
private fun Transition<Pose>.dimension(value: (Pose) -> Float) =
    animateFloat({ devMotion.fastSpatialSpec() }) {
        value(it)
    }

@Composable
internal fun OverdubMark(color: Color, phase: DevPhase, modifier: Modifier) {
    val motion = updateTransition(phase.pose)
    // Only the two top-facing poses vary the width of the opening.
    val extraAngle by motion.dimension { if (it.opening > 0f) it.opening - QUARTER else 0f }
    val open by motion.dimension { if (it.opening > 0f) 1f else 0f }
    val closed by motion.dimension { if (it.opening == 0f && it != Pose.Live) 1f else 0f }
    val breakAngle by motion.dimension { if (it == Pose.Broken) 32f else 0f }
    val travel by motion.dimension { it.distance }
    val axis by motion.dimension { it.axis }
    val side by motion.dimension { it.side }
    val turn by motion.dimension { it.turn }
    val round by motion.dimension { it.round }
    val held by motion.dimension { if (it == Pose.Held) 1f else 0f }
    val centered by motion.dimension { if (it.distance == 0f) 1f else 0f }
    val path = remember { Path() }
    val tilePath = remember { Path() }
    val notch = remember { Path() }
    val rotation = remember { Matrix() }

    Canvas(modifier) {
        val scale = size.minDimension / 68f
        val origin = Offset(28f + 4f * maxOf(centered, (-axis - 45f) / 45f), 36f - 4f * centered)
        val distance = travel.coerceIn(0f, 32.5f)
        val seam = breakAngle.coerceAtLeast(0f)
        // Live looks identical with a closed ring or an open quarter behind its tile.
        // Retain the incoming kind of rim, even when a spring is redirected mid-flight.
        val remaining = open.coerceAtLeast(0f) + closed.coerceAtLeast(0f)
        val live = (1f - remaining).coerceAtLeast(0f)
        val corner = if (remaining > 0f) open.coerceAtLeast(0f) / remaining else 0f
        val gap = (QUARTER * corner + extraAngle).coerceAtLeast(0f)
        val outer = 24f + 3f * centered
        val inner = 12f + 6f * centered
        withTransform({
            translate(center.x - 32f * scale, center.y - 32f * scale)
            scale(scale, scale, Offset.Zero)
        }) {
            // The ring, tile and pause slit share one parity fill. Overlap always
            // subtracts, even if a different phase interrupts the tile mid-flight.
            path.reset()
            path.fillType = PathFillType.EvenOdd
            if (seam > 0f || gap > 0f) {
                val sweep = (360f - gap - seam) / 2f
                path.sector(origin, outer, inner, axis + gap / 2f, sweep)
                path.sector(origin, outer, inner, axis + 180f + seam / 2f, sweep)
            } else {
                path.addOval(Rect(origin, outer))
                path.addOval(Rect(origin, inner))
            }
            val half = side / 2f
            val rounding = round.coerceIn(0f, 1f)
            val angle = axis * PI.toFloat() / 180f
            val tile = (origin + Offset(cos(angle), sin(angle)) * distance).insideMark(half, turn)
            tilePath.reset()
            tilePath.fillType = PathFillType.EvenOdd
            tilePath.addRoundRect(RoundRect(Rect(tile, half), CornerRadius(half * rounding)))
            val split = (held * 2f - 1f).coerceIn(0f, 1f) * 2.5f
            if (split > 0f)
                tilePath.addRect(Rect(tile.x - split, tile.y - half, tile.x + split, tile.y + half))
            rotation.reset()
            rotation.translate(tile.x, tile.y)
            rotation.rotateZ(turn)
            rotation.translate(-tile.x, -tile.y)
            tilePath.transform(rotation)
            if (gap > 0f && live > 0f) {
                val reach = projectedHalfWidth(half, turn - axis, rounding)
                // Continue the missing rim through the tile. Start at its nearest edge
                // so a resting tile that sits partly inside the gap stays intact.
                val cut = (distance - reach + live * outer).coerceIn(inner, outer)
                if (cut > inner) {
                    notch.reset()
                    notch.sector(origin, cut, inner, axis - gap / 2f, gap)
                    tilePath.op(tilePath, notch, PathOperation.Difference)
                }
            }
            path.addPath(tilePath)

            drawPath(path, color)
        }
    }
}

// On a quick reversal the tile can still be spinning as it springs out of the ring.
private fun Offset.insideMark(half: Float, turn: Float): Offset {
    val extent = projectedHalfWidth(half, turn, 0f)
    return Offset(x.coerceIn(extent, 64f - extent), y.coerceIn(extent, 64f - extent))
}

// A rounded square projects as a smaller square plus the radius of its corners.
private fun projectedHalfWidth(half: Float, degrees: Float, round: Float): Float {
    val radians = degrees * PI.toFloat() / 180f
    val radius = half * round
    return radius + (half - radius) * (abs(sin(radians)) + abs(cos(radians)))
}

private fun Path.sector(center: Offset, outer: Float, inner: Float, start: Float, sweep: Float) {
    arcTo(Rect(center, outer), start, sweep, true)
    arcTo(Rect(center, inner), start + sweep, -sweep, false)
    close()
}
