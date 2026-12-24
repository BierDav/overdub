package at.quickme.overdub.console

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Three rules hold it together:
 * - A rollout is a track, recorded from left to right over what is already there.
 * - Red is what is being recorded, and what needs somebody. Green works. Nothing else has a colour.
 * - A sentence says how things stand. The numbers are there for whoever wants to know more.
 */
class Colors(
    val ground: Color,
    val paper: Color,
    val sunk: Color,
    val ink: Color,
    val soft: Color,
    val line: Color,
    val red: Color,
    val redInk: Color,
    val redWash: Color,
    val green: Color,
    val blue: Color,
)

private val light =
    Colors(
        ground = Color(0xFFFFF8EE),
        paper = Color(0xFFFFFFFF),
        sunk = Color(0xFFF7EDDD),
        ink = Color(0xFF17142B),
        soft = Color(0xFF645F78),
        line = Color(0xFFE6DAC6),
        red = Color(0xFFD9341F),
        redInk = Color(0xFFB32413),
        redWash = Color(0xFFFDE8E3),
        green = Color(0xFF1F7A4D),
        blue = Color(0xFF2F2491),
    )
private val dark =
    Colors(
        ground = Color(0xFF14121F),
        paper = Color(0xFF1E1B2D),
        sunk = Color(0xFF28243A),
        ink = Color(0xFFF6EEE2),
        soft = Color(0xFFAAA4BE),
        line = Color(0xFF37324C),
        red = Color(0xFFF2553F),
        redInk = Color(0xFFFF9A8A),
        redWash = Color(0xFF3B2028),
        green = Color(0xFF5BC58F),
        blue = Color(0xFF9CC9FF),
    )

val LocalColors = staticCompositionLocalOf { light }
val colors
    @Composable get() = LocalColors.current

@Composable
fun Look(font: FontFamily, content: @Composable () -> Unit) {
    val isDark = isSystemInDarkTheme()
    val c = if (isDark) dark else light
    val scheme =
        (if (isDark) darkColorScheme() else lightColorScheme()).copy(
            primary = c.ink,
            onPrimary = c.ground,
            secondary = c.blue,
            background = c.ground,
            onBackground = c.ink,
            surface = c.paper,
            onSurface = c.ink,
            onSurfaceVariant = c.soft,
            surfaceContainerHigh = c.paper,
            outline = c.soft,
            outlineVariant = c.line,
            error = c.redInk,
        )
    fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
        TextStyle(fontFamily = font, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight)
    val bold = FontWeight.SemiBold
    val type =
        Typography(
            headlineLarge = style(32, 38, bold),
            headlineSmall = style(24, 30, bold),
            titleLarge = style(20, 26, bold),
            titleMedium = style(17, 24, bold),
            bodyLarge = style(17, 25),
            bodyMedium = style(16, 24),
            bodySmall = style(14, 20),
            labelLarge = style(16, 22, bold),
            labelMedium = style(14, 20),
            labelSmall = style(13, 18),
        )
    CompositionLocalProvider(LocalColors provides c) {
        MaterialTheme(scheme, typography = type) {
            Surface(color = c.ground, contentColor = c.ink, content = content)
        }
    }
}

@Composable
fun Card(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.paper)
            .border(1.dp, colors.line, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(20.dp),
        Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
fun Soft(text: String, modifier: Modifier = Modifier, small: Boolean = false) =
    Text(
        text,
        modifier,
        colors.soft,
        style =
            if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
    )

@Composable fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleLarge)

/** Puts a text into the clipboard. */
val LocalCopy = staticCompositionLocalOf<(String) -> Unit> { {} }

/** Text to copy, such as a command. */
@Composable
fun Code(text: String) {
    val copy = LocalCopy.current
    var isCopied by remember(text) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(colors.sunk)
            .padding(start = 14.dp, end = 4.dp)
    ) {
        SelectionContainer(Modifier.weight(1f).padding(vertical = 14.dp)) {
            Text(
                text,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
        }
        TextButton({
            copy(text)
            isCopied = true
        }) {
            Text(if (isCopied) "Copied" else "Copy", color = colors.soft)
        }
    }
}

/** Something went wrong, and what to do. */
@Composable
fun Trouble(text: String, action: (@Composable () -> Unit)? = null) =
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.redWash)
            .padding(16.dp),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), colors.redInk)
        action?.invoke()
    }

enum class Glyph {
    PAUSE,
    PLAY,
    NEXT,
    UNDO,
    PLUS,
}

@Composable
fun Action(
    text: String,
    glyph: Glyph? = null,
    isMain: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val content: @Composable () -> Unit = {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (glyph != null) Picture(glyph, if (isMain) colors.ground else colors.ink)
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
    val size = Modifier.heightIn(min = 44.dp)
    if (isMain) Button(onClick, size, enabled, RoundedCornerShape(10.dp)) { content() }
    else
        OutlinedButton(
            onClick,
            size,
            enabled,
            RoundedCornerShape(10.dp),
            ButtonDefaults.outlinedButtonColors(contentColor = colors.ink),
        ) {
            content()
        }
}

@Composable
private fun Picture(glyph: Glyph, color: Color) =
    Canvas(Modifier.size(14.dp)) {
        val w = size.width
        fun triangle(from: Float, to: Float) =
            drawPath(
                Path().apply {
                    moveTo(from, 0f)
                    lineTo(to, w / 2)
                    lineTo(from, w)
                    close()
                },
                color,
            )
        when (glyph) {
            Glyph.PAUSE ->
                for (x in listOf(0.1f, 0.6f)) drawRect(color, Offset(w * x, 0f), Size(w * 0.3f, w))
            Glyph.PLAY -> triangle(w * 0.1f, w)
            Glyph.NEXT -> {
                triangle(0f, w * 0.75f)
                drawRect(color, Offset(w * 0.78f, 0f), Size(w * 0.22f, w))
            }
            Glyph.UNDO -> {
                triangle(w / 2, 0f)
                triangle(w, w / 2)
            }
            Glyph.PLUS -> {
                drawRect(color, Offset(w * 0.42f, 0f), Size(w * 0.16f, w))
                drawRect(color, Offset(0f, w * 0.42f), Size(w, w * 0.16f))
            }
        }
    }

/** The logo, as it is in `assets/logo/logo-icon.svg`, without its background. */
@Composable
fun Mark(modifier: Modifier = Modifier) =
    Canvas(modifier.size(26.dp).semantics { contentDescription = "Overdub" }) {
        val ring = Stroke(size.width * 0.25f)
        drawArc(
            Color(0xFFF2452F),
            0f,
            270f,
            false,
            Offset(ring.width / 2, ring.width / 2),
            Size(size.width - ring.width, size.width - ring.width),
            style = ring,
        )
        drawArc(
            Color(0xFF6CBDFF),
            270f,
            90f,
            false,
            Offset(ring.width / 2, ring.width / 2),
            Size(size.width - ring.width, size.width - ring.width),
            style = ring,
        )
    }

/**
 * The steps of a rollout. What is recorded is filled, the head stands where it is now. While
 * nothing moves, the head is hollow.
 *
 * @param now how much of the current step is over, 0 to 1
 */
@Composable
fun Track(rollout: Rollout, now: Float, modifier: Modifier = Modifier) {
    val c = colors
    val isOver = rollout.state == State.DONE
    val color =
        when (rollout.state) {
            State.DONE -> c.green
            State.UNDONE,
            State.REPLACED -> c.soft
            else -> c.red
        }
    Column(modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        Canvas(
            Modifier.fillMaxWidth().height(36.dp).semantics {
                contentDescription = "Step ${rollout.step + 1} of ${rollout.plan.steps.size}"
            }
        ) {
            val gap = 4.dp.toPx()
            val width = (size.width - gap * (rollout.plan.steps.size - 1)) / rollout.plan.steps.size
            for (i in rollout.plan.steps.indices) {
                val filled =
                    if (isOver || i < rollout.step) 1f
                    else if (i == rollout.step) now.coerceIn(0.04f, 1f) else 0f
                segment(i * (width + gap), width, filled, color, c.sunk, i)
                if (i == rollout.step && rollout.state.isActive) {
                    val x = i * (width + gap) + width * filled
                    drawLine(
                        c.ink,
                        Offset(x, -4.dp.toPx()),
                        Offset(x, size.height + 4.dp.toPx()),
                        2.dp.toPx(),
                    )
                    val head = Offset(x, -4.dp.toPx())
                    drawCircle(
                        if (rollout.state == State.RUNNING) c.red else c.paper,
                        5.dp.toPx(),
                        head,
                    )
                    drawCircle(c.ink, 5.dp.toPx(), head, style = Stroke(2.dp.toPx()))
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((i, step) in rollout.plan.steps.withIndex()) Text(
                step.shown(),
                Modifier.weight(1f),
                if (i == rollout.step && rollout.state.isActive) c.ink else c.soft,
                style = MaterialTheme.typography.labelMedium,
                fontWeight =
                    if (i == rollout.step && rollout.state.isActive) FontWeight.SemiBold else null,
            )
        }
    }
}

/** A clip with the bars of a sound in it. They have no meaning, but are the same every time. */
private fun DrawScope.segment(
    x: Float,
    width: Float,
    filled: Float,
    color: Color,
    empty: Color,
    seed: Int,
) {
    drawRoundRect(empty, Offset(x, 0f), Size(width, size.height), CornerRadius(6.dp.toPx()))
    if (filled > 0)
        drawRoundRect(
            color.copy(alpha = 0.18f),
            Offset(x, 0f),
            Size(width * filled, size.height),
            CornerRadius(6.dp.toPx()),
        )
    val step = 5.dp.toPx()
    var at = x + step
    var n = seed * 7 + 3
    while (at < x + width - step / 2) {
        n = (n * 73 + 41) % 101
        val height = size.height * (0.22f + 0.6f * n / 101f)
        val isFilled = at <= x + width * filled
        drawLine(
            if (isFilled) color else color.copy(alpha = 0.12f),
            Offset(at, (size.height - height) / 2),
            Offset(at, (size.height + height) / 2),
            2.dp.toPx(),
        )
        at += step
    }
}

@Composable fun Dot(color: Color) = Box(Modifier.size(10.dp).clip(CircleShape).background(color))

@Composable
fun stateColor(state: State): Color =
    when (state) {
        State.RUNNING,
        State.DONE -> colors.green
        State.WAITING,
        State.PAUSED -> colors.red
        State.REPLACED,
        State.UNDONE -> colors.soft
    }

/** How many devices ran it over time, and how many went back. */
@Composable
fun Curve(points: List<Point>, modifier: Modifier = Modifier) {
    val c = colors
    val top = maxOf(points.maxOf { it.devices }, 1)
    Column(modifier, Arrangement.spacedBy(6.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Dot(c.blue)
            Soft("Devices that ran it, now ${points.last().devices}", small = true)
            Dot(c.red)
            Soft("Went back, now ${points.last().failed}", small = true)
        }
        Canvas(
            Modifier.fillMaxWidth().height(140.dp).semantics {
                contentDescription =
                    "${points.last().devices} devices ran it, ${points.last().failed} went back"
            }
        ) {
            fun at(i: Int, value: Int) =
                Offset(
                    size.width * i / (points.size - 1).coerceAtLeast(1),
                    size.height - (size.height - 4.dp.toPx()) * value / top,
                )
            for (share in listOf(0f, 0.5f, 1f)) drawLine(
                c.line,
                Offset(0f, size.height * share),
                Offset(size.width, size.height * share),
                1.dp.toPx(),
            )
            fun line(color: Color, value: (Point) -> Int) {
                val path = Path()
                points.forEachIndexed { i, p ->
                    val o = at(i, value(p))
                    if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
                }
                drawPath(path, color, style = Stroke(2.5.dp.toPx()))
            }
            line(c.blue) { it.devices }
            line(c.red) { it.failed }
        }
        Row {
            Soft(ago(points.first().at), Modifier.weight(1f), small = true)
            Soft(ago(points.last().at), small = true)
        }
    }
}
