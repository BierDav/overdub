package at.quickme.overdub.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import at.quickme.overdub.dev.DevPhase

@Composable
internal fun sheetColors() =
    if (LocalDevDark.current ?: isSystemInDarkTheme())
        darkColorScheme(
            primary = Color(0xfff4f3f1),
            onPrimary = Color(0xff1b191a),
            surface = Color(0xff191b1e),
            onSurface = Color(0xfff4f5f7),
            onSurfaceVariant = Color(0xffc7cbd3),
            surfaceContainer = Color(0xff292d33),
            outlineVariant = Color(0xff353a40),
            error = Color(0xffff9187),
            onError = Color(0xff40100c),
        )
    else
        lightColorScheme(
            primary = Color(0xff1b191a),
            onPrimary = Color.White,
            surface = Color.White,
            onSurface = Color(0xff201f2d),
            onSurfaceVariant = Color(0xff565662),
            surfaceContainer = Color(0xfff1f3f6),
            outlineVariant = Color(0xffe9ebef),
            error = Color(0xffb33429),
        )

@Composable
internal fun SheetHeader(close: () -> Unit, closeModifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OverdubMark(colors.onSurface, DevPhase.LIVE, Modifier.size(22.dp))
        Text(
            "Overdub",
            Modifier.padding(start = 7.dp).weight(1f),
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
        Box(
            closeModifier
                .size(40.dp)
                .focusOutline()
                .semantics { contentDescription = "Close controls" }
                .clip(CircleShape)
                .clickable(onClickLabel = "Close controls", role = Role.Button, onClick = close),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(28.dp).background(colors.surfaceContainer, CircleShape)) {
                val d = 4.dp.toPx()
                drawLine(
                    colors.onSurface,
                    center - Offset(d, d),
                    center + Offset(d, d),
                    1.4.dp.toPx(),
                )
                drawLine(
                    colors.onSurface,
                    center - Offset(d, -d),
                    center + Offset(d, -d),
                    1.4.dp.toPx(),
                )
            }
        }
    }
}

@Composable
internal fun Title(text: String) {
    Text(
        text,
        Modifier.semantics { heading() }.padding(bottom = 8.dp),
        fontSize = 22.sp,
        lineHeight = 25.sp,
        letterSpacing = (-.66).sp,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
internal fun Hint(text: String, small: Boolean = false) {
    Text(
        text,
        Modifier.padding(bottom = 12.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = if (small) 12.sp else 14.sp,
        lineHeight = if (small) 16.sp else 20.sp,
    )
}

internal enum class Style {
    Primary,
    Secondary,
    Plain,
    DangerText,
    Danger,
}

@Composable
internal fun Action(text: String, style: Style = Style.Primary, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val background =
        when (style) {
            Style.Primary -> colors.primary
            Style.Danger -> colors.error
            Style.Secondary -> colors.surfaceContainer
            Style.Plain,
            Style.DangerText -> Color.Transparent
        }
    val ink =
        when (style) {
            Style.Primary -> colors.onPrimary
            Style.Danger -> colors.onError
            Style.DangerText -> colors.error
            else -> colors.primary
        }
    Box(
        Modifier.fillMaxWidth()
            .padding(top = 3.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(background)
            .focusOutline()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 45.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = ink,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
    }
    if (background != Color.Transparent) Spacer(Modifier.height(5.dp))
}

@Composable
internal fun Code(text: String, large: Boolean = false) {
    SelectionContainer(modifier = Modifier.focusProperties { canFocus = false }) {
        Text(
            text,
            Modifier.fillMaxWidth()
                .padding(bottom = 10.dp)
                .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(10.dp))
                .padding(13.dp),
            fontFamily = FontFamily.Monospace,
            fontSize = if (large) 21.sp else 13.sp,
            fontWeight = if (large) FontWeight.SemiBold else FontWeight.Normal,
            lineHeight = if (large) 28.sp else 20.sp,
            textAlign = if (large) TextAlign.Center else TextAlign.Start,
        )
    }
}

internal enum class RowIcon {
    Laptop,
    Camera,
    Link,
}

@Composable
private fun RowGlyph(icon: RowIcon) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(20.dp)) {
        scale(size.width / 20f, pivot = Offset.Zero) {
            val stroke = Stroke(width = 1.5f)
            when (icon) {
                RowIcon.Laptop -> {
                    drawRect(color, Offset(3f, 4f), Size(14f, 11f), style = stroke)
                    drawLine(color, Offset(1f, 16f), Offset(19f, 16f), 1.5f)
                }
                RowIcon.Camera -> {
                    drawRect(color, Offset(2f, 6f), Size(16f, 11f), style = stroke)
                    drawLine(color, Offset(7f, 4f), Offset(13f, 4f), 2f)
                    drawCircle(color, 3f, Offset(10f, 11.5f), style = stroke)
                }
                RowIcon.Link ->
                    rotate(-45f, Offset(10f, 10f)) {
                        drawRoundRect(
                            color,
                            Offset(0f, 6f),
                            Size(9f, 8f),
                            CornerRadius(4f),
                            style = stroke,
                        )
                        drawRoundRect(
                            color,
                            Offset(11f, 6f),
                            Size(9f, 8f),
                            CornerRadius(4f),
                            style = stroke,
                        )
                        drawLine(color, Offset(6f, 10f), Offset(14f, 10f), 2f)
                    }
            }
        }
    }
}

@Composable
internal fun Item(
    icon: RowIcon,
    title: String,
    detail: String,
    forget: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f)
                .focusOutline()
                .clickable(role = Role.Button, onClick = onClick)
                .padding(
                    horizontal = if (LocalTelevision.current) 10.dp else 0.dp,
                    vertical = 12.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RowGlyph(icon)
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(detail, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 18.sp)
            }
            Canvas(Modifier.size(16.dp)) {
                val d = 5.dp.toPx()
                val x = if (layoutDirection == LayoutDirection.Rtl) -d else d
                val tip = center + Offset(x / 2, 0f)
                drawLine(colors.onSurfaceVariant, tip - Offset(x, d), tip, 1.4.dp.toPx())
                drawLine(colors.onSurfaceVariant, tip, tip + Offset(-x, d), 1.4.dp.toPx())
            }
        }
        if (forget != null)
            Box(
                Modifier.size(42.dp)
                    .focusOutline()
                    .clip(CircleShape)
                    .clickable(onClickLabel = "Forget $title", role = Role.Button, onClick = forget)
                    .semantics { contentDescription = "Forget $title" },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(20.dp)) {
                    for (i in -1..1) drawCircle(
                        colors.onSurface,
                        1.5.dp.toPx(),
                        center + Offset((i * 6).dp.toPx(), 0f),
                    )
                }
            }
    }
}

@Composable
internal fun Modifier.focusOutline(): Modifier {
    var focused by remember { mutableStateOf(false) }
    val observed = onFocusChanged { focused = it.isFocused }
    return if (focused) observed.border(3.dp, Color(0xff5297f5), RoundedCornerShape(10.dp))
    else observed
}
