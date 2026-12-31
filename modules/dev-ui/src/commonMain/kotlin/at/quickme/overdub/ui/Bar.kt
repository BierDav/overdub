package at.quickme.overdub.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import at.quickme.overdub.dev.DevActivity
import at.quickme.overdub.dev.DevPhase
import at.quickme.overdub.dev.DevPhase.*

internal enum class Tone(val paper: Color, val ink: Color, val night: Color, val light: Color) {
    Quiet(Color(0xffededef), Color(0xff434354), Color(0xff242528), Color(0xffc7c9cd)),
    Live(Color(0xffdbf4e8), Color(0xff095439), Color(0xff172d26), Color(0xffa4d5bd)),
    Busy(Color(0xffdeedff), Color(0xff174887), Color(0xff1a293d), Color(0xffb0c9eb)),
    Warning(Color(0xffffebc5), Color(0xff784108), Color(0xff34291c), Color(0xffe6c398)),
    Error(Color(0xffffe3de), Color(0xff952f25), Color(0xff392321), Color(0xfff0b4ab)),
    Held(Color(0xffe1f3f5), Color(0xff155964), Color(0xff172e32), Color(0xffa4d3da)),
}

internal val DevPhase.tone
    get() =
        when (this) {
            OFF,
            WAITING -> Tone.Quiet
            LIVE,
            APPLIED,
            RESTARTED -> Tone.Live
            PAUSED -> Tone.Held
            DISCONNECTED,
            NEEDS_BUILD,
            RESTORED,
            BASE_RESTORED -> Tone.Warning
            REFUSED,
            UNAVAILABLE,
            BUILD_FAILED,
            CRASHED -> Tone.Error
            else -> Tone.Busy
        }

internal val DevPhase.title
    get() =
        when (this) {
            OFF -> "Hot reload off"
            CONNECTING -> "Connecting…"
            WAITING -> "Waiting for edits"
            BUILDING -> "Compiling…"
            BUILD_FAILED -> "Build failed"
            DOWNLOADING -> "Loading edit…"
            LINKING -> "Linking…"
            APPLYING -> "Applying edit…"
            APPLIED -> "Edit applied"
            RESTARTED -> "UI restarted"
            LIVE -> "Live"
            PAUSED -> "Snapshot"
            DISCONNECTED -> "Reconnecting…"
            NEEDS_BUILD -> "New build needed"
            REFUSED -> "Change refused"
            UNAVAILABLE -> "Cannot connect"
            RESTORED -> "Preview restored"
            BASE_RESTORED -> "App restored"
            CRASHED -> "Preview crashed"
        }

/**
 * Place at the top edge of an edge-to-edge window. Paint first, then inset the content.
 *
 * While the bar is at the top, the status icons of Android and iOS follow [darkTheme] instead of
 * the color that the app sets. They return to the app when the bar leaves.
 */
@Composable
fun OverdubDevBar(
    activity: DevActivity,
    detail: String,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    insets: WindowInsets = devInsets(),
    waitTrack: DevWaitTrack = DevWaitTrack.Ticks,
    darkTheme: Boolean = LocalDevDark.current ?: isSystemInDarkTheme(),
) {
    StatusBar(
        activity,
        detail,
        onOpen,
        modifier,
        insets,
        waitTrack,
        darkTheme,
        Placement.Top,
        icons = statusIcons(),
    )
}

internal enum class Placement {
    Top,
    Rail,
    Compact,
    /** A bubble that can be as narrow as its icon, which stays at this edge as it grows. */
    BubbleLeft,
    BubbleRight,
}

/** The bubble while only its icon shows, and with the status next to it. */
internal val bubbleIcon = 44.dp
internal val bubbleStatus = 212.dp

@Composable
internal fun StatusBar(
    activity: DevActivity,
    detail: String,
    onOpen: () -> Unit,
    modifier: Modifier,
    insets: WindowInsets,
    waitTrack: DevWaitTrack,
    dark: Boolean,
    placement: Placement,
    open: Boolean = false,
    icons: StatusIcons? = null,
) {
    var atTop by remember { mutableStateOf(false) }
    if (icons != null && atTop)
        DisposableEffect(icons, dark) {
            val held = icons.hold(overDark = dark)
            onDispose { held.close() }
        }
    val bubble = placement == Placement.BubbleLeft || placement == Placement.BubbleRight
    val rail = placement == Placement.Rail
    val compact = placement == Placement.Compact || bubble
    val phase = activity.phase
    val tone = phase.tone
    val paper by
        animateColorAsState(if (dark) tone.night else tone.paper, devMotion.defaultEffectsSpec())
    val ink by
        animateColorAsState(if (dark) tone.light else tone.ink, devMotion.defaultEffectsSpec())
    val working = tone == Tone.Busy || phase == DISCONNECTED
    val fraction = activity.fraction?.coerceIn(0f, 1f)
    val progress = remember { ReloadProgress() }
    val wait = if (phase == DISCONNECTED) waitCycle() else null
    val latest by rememberUpdatedState(activity)
    // Keep a single finish animation even when the outcome changes during the fade.
    // Sample the newest byte count after each spring instead of cancelling for every packet.
    LaunchedEffect(if (tone == Tone.Busy) phase else OFF, activity.build, fraction != null) {
        if (phase == DOWNLOADING && fraction != null)
            snapshotFlow { latest }.collect { progress.update(it) }
        else progress.update(activity)
    }
    val surface =
        modifier
            .onGloballyPositioned { atTop = it.positionInWindow().y <= 0f }
            .drawBehind {
                drawRect(paper)
                // Only the paint changes direction. Keep text, hit testing and insets upright.
                if (rail) {
                    val delta = (size.width - size.height) / 2f
                    rotate(-90f) {
                        inset(delta, -delta) {
                            drawTrack(progress, ink, waitTrack, wait, compact = false, rtl = false)
                        }
                    }
                } else
                    drawTrack(
                        progress,
                        ink,
                        waitTrack,
                        wait,
                        compact,
                        layoutDirection == LayoutDirection.Rtl,
                    )
            }
            .clickable(
                onClickLabel = if (open) "Close controls" else "Open Overdub",
                role = Role.Button,
                onClick = onOpen,
            )
            .semantics {
                liveRegion = LiveRegionMode.Polite
                if (working)
                    progressBarRangeInfo =
                        if (fraction == null) ProgressBarRangeInfo.Indeterminate
                        else ProgressBarRangeInfo(fraction, 0f..1f)
            }
            .windowInsetsPadding(insets)
    if (rail) {
        Column(
            surface
                .fillMaxHeight()
                .width(maxOf(60.dp, with(LocalDensity.current) { 60.sp.toDp() })),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        ) {
            OverdubMark(ink, phase, Modifier.size(26.dp))
            Text(
                phase.shortTitle,
                modifier =
                    Modifier.clearAndSetSemantics {
                        contentDescription = "${phase.title}, $detail"
                    },
                color = ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 16.sp,
                maxLines = 1,
            )
        }
        return
    }
    if (bubble) {
        val iconRight = placement == Placement.BubbleRight
        // A row starts on the right in a right-to-left layout. The icon has to stay where it is.
        val iconFirst = iconRight == (LocalLayoutDirection.current == LayoutDirection.Rtl)
        Row(
            surface
                .fillMaxWidth()
                .height(bubbleIcon)
                .atLeast(bubbleStatus, iconRight)
                .padding(horizontal = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (iconFirst) OverdubMark(ink, phase, Modifier.size(22.dp)) else Chevron(ink, open)
            StatusLabels(phase, detail, ink, compact = true)
            if (iconFirst) Chevron(ink, open) else OverdubMark(ink, phase, Modifier.size(22.dp))
        }
        return
    }
    Row(
        surface
            .fillMaxWidth()
            .heightIn(min = if (compact) 52.dp else 39.dp)
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OverdubMark(ink, phase, Modifier.size(22.dp))
        StatusLabels(phase, detail, ink, compact)
        Chevron(ink)
    }
}

/**
 * Lays the content out in this [width] even in a narrower bubble, which then shows one end of it.
 */
internal fun Modifier.atLeast(width: Dp, right: Boolean) = layout { content, constraints ->
    val full = maxOf(constraints.maxWidth, width.roundToPx())
    val placed = content.measure(constraints.copy(minWidth = full, maxWidth = full))
    layout(constraints.maxWidth, placed.height) {
        placed.place(if (right) constraints.maxWidth - full else 0, 0)
    }
}

private fun DrawScope.drawTrack(
    progress: ReloadProgress,
    ink: Color,
    waitTrack: DevWaitTrack,
    wait: State<Float>?,
    compact: Boolean,
    rtl: Boolean,
) {
    if (progress.opacity.value > 0f) {
        val width = size.width * progress.fill.value
        drawRect(
            ink.copy(alpha = .17f * progress.opacity.value),
            Offset(if (rtl) size.width - width else 0f, 0f),
            Size(width, size.height),
        )
    }
    if (!compact)
        drawRect(ink.copy(alpha = .14f), Offset(0f, size.height - 1f), Size(size.width, 1f))
    if (wait != null) drawWait(waitTrack, ink, wait.value)
}

private val DevPhase.shortTitle
    get() =
        when (this) {
            OFF -> "Off"
            CONNECTING -> "Connect"
            WAITING -> "Ready"
            BUILDING -> "Build"
            BUILD_FAILED -> "Failed"
            DOWNLOADING -> "Load"
            LINKING -> "Link"
            APPLYING -> "Apply"
            APPLIED -> "Applied"
            RESTARTED -> "Restart"
            LIVE -> "Live"
            PAUSED -> "Paused"
            DISCONNECTED -> "Retry"
            NEEDS_BUILD -> "Rebuild"
            REFUSED -> "Refused"
            UNAVAILABLE -> "Offline"
            RESTORED,
            BASE_RESTORED -> "Back"
            CRASHED -> "Crash"
        }

@Composable
private fun RowScope.StatusLabels(phase: DevPhase, detail: String, ink: Color, compact: Boolean) {
    if (compact) {
        Column(Modifier.weight(1f)) {
            Text(
                phase.title,
                color = ink,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                detail,
                color = ink.copy(alpha = .82f),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else {
        AnimatedContent(
            phase,
            modifier = Modifier.weight(1.6f),
            transitionSpec = {
                (slideInVertically(devMotion.fastSpatialSpec()) { it } +
                    fadeIn(devMotion.defaultEffectsSpec())) togetherWith
                    (slideOutVertically(devMotion.fastSpatialSpec()) { -it } +
                        fadeOut(devMotion.fastEffectsSpec()))
            },
        ) {
            Text(
                it.title,
                color = ink,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-.15).sp,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            detail,
            Modifier.weight(1f),
            color = ink,
            textAlign = TextAlign.End,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Chevron(ink: Color, up: Boolean = false) {
    androidx.compose.foundation.Canvas(Modifier.size(14.dp).rotate(if (up) 180f else 0f)) {
        val stroke = 1.5.dp.toPx()
        drawLine(
            ink,
            Offset(size.width * .22f, size.height * .38f),
            Offset(center.x, size.height * .66f),
            stroke,
        )
        drawLine(
            ink,
            Offset(center.x, size.height * .66f),
            Offset(size.width * .78f, size.height * .38f),
            stroke,
        )
    }
}

@Composable
internal fun devInsets() =
    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
