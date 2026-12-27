package com.efira.app.ui.filters

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.abs
import kotlin.math.roundToInt

/** Checkbox; [partly] shows a dash for a partially selected group. */
@Composable
internal fun TickBox(checked: Boolean, partly: Boolean = false) {
    val colors = appColors
    val box = RoundedCornerShape(4.dp)
    val filled = checked || partly
    val empty = if (colors.isDark) colors.input.copy(alpha = colors.input.alpha * 0.3f) else colors.primary.copy(alpha = 0f)
    val fill by animateColorAsState(if (filled) colors.primary else empty, tween(TICK_MS), label = "tickFill")
    val edge by animateColorAsState(if (filled) colors.primary else colors.input, tween(TICK_MS), label = "tickEdge")
    val mark by animateFloatAsState(if (filled) 1f else 0f, tween(TICK_MS), label = "tickMark")
    // Keep the last mark while it fades out.
    val shown = remember { intArrayOf(R.drawable.ic_check) }
    when {
        checked -> shown[0] = R.drawable.ic_check
        partly -> shown[0] = R.drawable.ic_minus
    }
    Box(Modifier.size(14.dp).background(fill, box).border(1.dp, edge, box), contentAlignment = Alignment.Center) {
        if (mark > 0f) AppIcon(shown[0], Modifier.graphicsLayer { alpha = mark }, tint = colors.onPrimary, size = 12.dp)
    }
}

/** Transition time for ticks and for chip frames and text. */
private const val TICK_MS = 150

/** A menu's choices that go together: their [title] over a row of [TickLabel]s. */
@Composable
internal fun TicksRow(title: String, ticks: @Composable RowScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 2.dp, end = 2.dp, top = 10.dp, bottom = 6.dp)) {
        Text(title, style = AppType.sm, color = appColors.foreground, maxLines = 1, modifier = Modifier.padding(start = 6.dp, bottom = 2.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(TICKS_GAP), content = ticks)
    }
}

/** Between two [TickLabel]s. */
internal val TICKS_GAP = 12.dp

/** A checkbox with its [label], no frame. */
@Composable
internal fun TickLabel(checked: Boolean, label: String, onClick: () -> Unit) {
    val ink by animateColorAsState(if (checked) appColors.foreground else appColors.mutedForeground, tween(TICK_MS), label = "tickLabel")
    Row(
        Modifier.height(32.dp).pressable(onClick, shape = RoundedCornerShape(6.dp), pressedScale = 0.96f).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TickBox(checked)
        Text(label, style = AppType.xsMedium, color = ink, maxLines = 1)
    }
}

/** Multi-select chip with a checkbox. */
@Composable
internal fun ToggleChip(active: Boolean, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) =
    ToggleChip(active, onClick, modifier) { ink -> Text(label, style = AppType.xsMedium, color = ink, maxLines = 1) }

/** The chip with contents of its own, in the text colour they are given. */
@Composable
internal fun ToggleChip(active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable RowScope.(Color) -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    val fill by animateColorAsState(colors.primary.copy(alpha = if (!active) 0f else if (colors.isDark) 0.1f else 0.05f), tween(TICK_MS), label = "chipFill")
    val edge by animateColorAsState(colors.primary.copy(alpha = if (!active) 0f else if (colors.isDark) 0.2f else 0.3f), tween(TICK_MS), label = "chipEdge")
    val ink by animateColorAsState(if (active) colors.foreground else colors.mutedForeground, tween(TICK_MS), label = "chipText")
    Row(
        modifier
            .background(fill, shape)
            .border(1.dp, edge, shape)
            .pressable(onClick, shape = shape, pressedScale = 0.96f)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TickBox(active)
        content(ink)
    }
}

@Composable
internal fun Reveal(shown: Boolean, modifier: Modifier = Modifier, top: Dp = 0.dp, content: @Composable ColumnScope.() -> Unit) {
    AnimatedVisibility(
        shown,
        modifier = modifier,
        enter = expandVertically(tween(200, easing = androidx.compose.animation.core.CubicBezierEasing(0f, 0f, 0.58f, 1f)), expandFrom = Alignment.Top) + fadeIn(tween(200)),
        exit = shrinkVertically(tween(200, easing = androidx.compose.animation.core.CubicBezierEasing(0f, 0f, 0.58f, 1f)), shrinkTowards = Alignment.Top) + fadeOut(tween(200)),
    ) {
        Column(Modifier.fillMaxWidth().padding(top = top), content = content)
    }
}

@Composable
internal fun FoldArrow(open: Boolean, tint: Color, size: Dp = 14.dp) {
    val turn by animateFloatAsState(if (open) 180f else 0f, tween(200), label = "fold")
    AppIcon(R.drawable.ic_arrow_down, Modifier.rotate(turn), tint = tint, size = size)
}

/** Range slider; [onChange] fires while dragging, [onCommit] once a thumb is released. */
@Composable
internal fun RangeSlider(value: IntRange, bounds: IntRange, onChange: (IntRange) -> Unit, onCommit: (IntRange) -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    val commit by rememberUpdatedState(onCommit)
    BoxWithConstraints(
        modifier
            .height(24.dp)
            .pointerInput(bounds) {
                val thumb = 6.dp.toPx()
                fun valueAt(x: Float): Int {
                    val fraction = ((x - thumb) / (size.width - 2 * thumb)).coerceIn(0f, 1f)
                    return (bounds.first + fraction * (bounds.last - bounds.first)).roundToInt()
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val at = valueAt(down.position.x)
                    // Move the thumb nearer the touch; if both share one value, the one on the touch's side.
                    val start = current.first
                    val end = current.last
                    var moveEnd = abs(at - end) < abs(at - start) || (start == end && at > end)
                    var range = if (moveEnd) start..maxOf(start, at) else minOf(at, end)..end
                    change(range)
                    drag(down.id) { pointer ->
                        pointer.consume()
                        val next = valueAt(pointer.position.x)
                        range = if (moveEnd) {
                            if (next < range.first) { moveEnd = false; next..range.first } else range.first..next
                        } else {
                            if (next > range.last) { moveEnd = true; range.last..next } else next..range.last
                        }
                        change(range)
                    }
                    commit(range)
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val span = (bounds.last - bounds.first).coerceAtLeast(1)
        val thumb = 12.dp
        val trackWidth = maxWidth - thumb
        val from = trackWidth * ((value.first - bounds.first).toFloat() / span)
        val to = trackWidth * ((value.last - bounds.first).toFloat() / span)
        Box(Modifier.padding(horizontal = thumb / 2).fillMaxWidth().height(4.dp).clip(CircleShape).background(colors.border))
        Box(Modifier.offset(x = thumb / 2 + from).width(to - from).height(4.dp).background(colors.primary))
        for (position in listOf(from, to)) {
            Box(
                Modifier
                    .offset(x = position)
                    .size(thumb)
                    .shadow(1.dp, CircleShape)
                    .background(Color.White, CircleShape)
                    .border(1.dp, colors.primary, CircleShape),
            )
        }
    }
}
