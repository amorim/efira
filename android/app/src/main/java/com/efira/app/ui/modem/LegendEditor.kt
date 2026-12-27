package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.Rat
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.FieldError
import com.efira.app.ui.settings.FieldLabel
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetDialog
import com.efira.app.ui.settings.SetInput
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/** The technologies with legends of their own, and the rates' (null), which colour only the map track. */
private val LEGEND_GROUPS = listOf(Rat.LTE, Rat.NR, Rat.WCDMA, Rat.GSM, Rat.CDMA, null)

/** The legend group [rat]'s measurements go by. */
internal fun legendGroup(rat: Rat?): Rat = when (rat) {
    null -> Rat.LTE
    Rat.EVDO -> Rat.CDMA
    else -> rat
}

/**
 * The colour legends of one technology at a time ([group]); [mark]: a legend's note and its colour, null for one as built
 * in. [reset]: its text and action, null with nothing to reset.
 */
@Composable
internal fun LegendsOption(group: Rat?, onGroup: (Rat?) -> Unit, legends: Legends, mark: @Composable (LegendKey) -> Pair<String, Color>?, reset: Pair<String, () -> Unit>?, onEdit: (LegendKey) -> Unit) {
    val rates = stringResource(R.string.customize_legend_rates)
    Column(Modifier.padding(top = 14.dp)) {
        Text(stringResource(R.string.customize_legend), style = AppType.smMedium, color = appColors.foreground, modifier = Modifier.padding(horizontal = 16.dp))
        Segmented(LEGEND_GROUPS.map { Segment(it, it?.label ?: rates) }, group, onGroup, Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp))
        AnimatedContent(
            group,
            transitionSpec = {
                (fadeIn(tween(LEGEND_IN_MS, delayMillis = LEGEND_OUT_MS / 2)) togetherWith fadeOut(tween(LEGEND_OUT_MS))) using SizeTransform(clip = false) { _, _ -> tween(LEGEND_IN_MS) }
            },
            label = "legends",
        ) { shown ->
            Column {
                for (key in LegendKey.entries.filter { it.rat == shown }) LegendRow(key, legends.of(key), mark(key)) { onEdit(key) }
                // The pages draw rates without a legend.
                if (shown == null) RowNote(stringResource(R.string.customize_legend_rates_hint), Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp))
            }
        }
        AnimatedVisibility(reset != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            // Keeps the button while it folds away.
            var last by remember { mutableStateOf(reset) }
            if (reset != null) last = reset
            last?.let { (text, act) -> SetButton(text, act, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), icon = R.drawable.ic_undo) }
        }
    }
}

/** Another technology's legends, ms. */
private const val LEGEND_OUT_MS = 90
private const val LEGEND_IN_MS = 200

@Composable
private fun LegendRow(key: LegendKey, legend: Legend, mark: Pair<String, Color>?, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(onClick, shape = RectangleShape, pressedScale = 1f).heightIn(min = 42.dp).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(key.title, style = AppType.sm, color = colors.foreground, maxLines = 1)
                Text("  ${key.unit}", style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
            }
            if (mark != null) Text(mark.first, style = AppType.xs, color = mark.second, maxLines = 1)
        }
        LegendStrip(legend, Modifier.width(120.dp).height(10.dp), even = key.rat == null)
        AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
    }
}

/** Ranges by their size, or [even]: one width each (rates, whose steps grow by about three times each). */
@Composable
private fun LegendStrip(legend: Legend, modifier: Modifier, even: Boolean = false) {
    Canvas(modifier.clip(RoundedCornerShape(3.dp))) {
        val span = (legend.top - legend.bottom).takeIf { it > 0 } ?: return@Canvas
        val last = legend.colors.size
        for (index in legend.colors.indices) {
            val from = if (even) (last - 1 - index) * size.width / last else ((legend.bounds[index + 1] - legend.bottom) / span * size.width).toFloat()
            val to = if (even) (last - index) * size.width / last else ((legend.bounds[index] - legend.bottom) / span * size.width).toFloat()
            drawRect(legend.colors[index], Offset(from, 0f), Size((to - from).coerceAtLeast(0f), size.height))
        }
    }
}

private sealed interface LegendAsk {
    data class Bound(val index: Int) : LegendAsk
    data class Split(val range: Int) : LegendAsk
    data class Paint(val range: Int) : LegendAsk
}

@Composable
internal fun LegendEditor(key: LegendKey, legend: Legend, onChange: (Legend) -> Unit) {
    val colors = appColors
    var ask by remember { mutableStateOf<LegendAsk?>(null) }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.legend_editor_hint), style = AppType.xs, color = colors.mutedForeground)
        LegendStrip(legend, Modifier.fillMaxWidth().padding(top = 4.dp).height(14.dp), even = key.rat == null)
        Row {
            Text(trim(legend.bottom), style = TableNumber, color = colors.mutedForeground)
            Spacer(Modifier.weight(1f))
            Text(trim(legend.top), style = TableNumber, color = colors.mutedForeground)
        }
    }
    val last = legend.colors.size
    for (index in 0..last) {
        BoundRow(legend.bounds[index], key.unit) { ask = LegendAsk.Bound(index) }
        if (index < last) {
            RangeRow(
                legend.colors[index],
                canMerge = index < last - 1,
                onSplit = { ask = LegendAsk.Split(index) },
                onPaint = { ask = LegendAsk.Paint(index) },
                onMerge = { onChange(legend.merge(index)) },
            )
        }
    }
    Spacer(Modifier.height(16.dp))

    when (val shown = ask) {
        is LegendAsk.Bound -> {
            val above = legend.bounds.getOrNull(shown.index - 1)
            val below = legend.bounds.getOrNull(shown.index + 1)
            val title = when (shown.index) {
                0 -> stringResource(R.string.legend_top)
                last -> stringResource(R.string.legend_bottom)
                else -> stringResource(R.string.legend_bound)
            }
            val description = when {
                above != null && below != null -> stringResource(R.string.legend_between, trim(below), trim(above))
                below != null -> stringResource(R.string.legend_above, trim(below))
                else -> stringResource(R.string.legend_below, trim(above ?: 0.0))
            }
            NumberDialog(title, description, legend.bounds[shown.index], { value -> (above == null || value < above) && (below == null || value > below) }, { value ->
                onChange(legend.withBound(shown.index, value))
                ask = null
            }) { ask = null }
        }
        is LegendAsk.Split -> {
            val upper = legend.bounds[shown.range]
            val lower = legend.bounds[shown.range + 1]
            val middle = (upper + lower) / 2
            NumberDialog(
                stringResource(R.string.legend_split), stringResource(R.string.legend_split_description, trim(lower), trim(upper)),
                if (middle % 1.0 == 0.0 || upper - lower < 2) middle else kotlin.math.round(middle), { value -> value < upper && value > lower }, { value ->
                    onChange(legend.split(shown.range, value))
                    ask = null
                },
            ) { ask = null }
        }
        is LegendAsk.Paint -> ColorDialog(
            stringResource(R.string.legend_color, trim(legend.bounds[shown.range + 1]), trim(legend.bounds[shown.range])),
            legend.colors[shown.range],
            { color ->
                onChange(legend.withColor(shown.range, color))
                ask = null
            },
        ) { ask = null }
        null -> Unit
    }
}

@Composable
private fun BoundRow(value: Double, unit: String, onClick: () -> Unit) {
    val colors = appColors
    Box(Modifier.fillMaxWidth().padding(vertical = 1.dp), contentAlignment = Alignment.Center) {
        Row(
            Modifier.pressable(onClick, shape = RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(trim(value), style = TableNumber, color = colors.foreground)
            Text(unit, style = AppType.px11, color = colors.mutedForeground)
            AppIcon(R.drawable.ic_edit, tint = colors.mutedForeground, size = 12.dp)
        }
    }
}

@Composable
private fun RangeRow(color: Color, canMerge: Boolean, onSplit: () -> Unit, onPaint: () -> Unit, onMerge: () -> Unit) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        SheetIcon(R.drawable.ic_add_circle, stringResource(R.string.legend_add), onSplit)
        Box(
            Modifier.width(120.dp).height(26.dp).pressable(onPaint, shape = RoundedCornerShape(6.dp), pressedScale = 0.96f).background(color)
                .border(1.dp, colors.foreground.copy(alpha = 0.12f), RoundedCornerShape(6.dp)),
        )
        if (canMerge) SheetIcon(R.drawable.ic_delete, stringResource(R.string.legend_remove), onMerge) else Spacer(Modifier.size(36.dp))
    }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.4f))
}

/** An empty field means [initial] (shown as the placeholder), so a split can take the middle at once. */
@Composable
private fun NumberDialog(title: String, description: String, initial: Double, valid: (Double) -> Boolean, onDone: (Double) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val value = if (text.isBlank()) initial else text.trim().replace(',', '.').replace('−', '-').toDoubleOrNull()
    val ok = value != null && valid(value)
    SetDialog(title, description, onDismiss, footer = {
        SetButton(stringResource(R.string.legend_save), { if (ok) onDone(value!!) }, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY, enabled = ok)
        SetButton(stringResource(R.string.legend_cancel), onDismiss, Modifier.fillMaxWidth())
    }) {
        SetInput(
            text, { text = it }, autoFocus = true, onAction = { if (ok) onDone(value!!) },
            placeholder = trim(initial).replace('−', '-'), keyboardType = KeyboardType.Number,
        )
        if (!ok) FieldError(stringResource(R.string.legend_invalid))
    }
}

@Composable
internal fun ColorDialog(title: String, current: Color, onDone: (Color) -> Unit, onDismiss: () -> Unit) {
    val colors = appColors
    var picked by remember { mutableStateOf(current) }
    var hex by remember { mutableStateOf(Legends.hex(current)) }
    // The shades' base: a palette colour or typed hex, not a tapped shade, so the ramp stays put.
    var family by remember { mutableStateOf(current) }
    SetDialog(title, null, onDismiss, footer = {
        SetButton(stringResource(R.string.legend_save), { onDone(picked) }, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY)
        SetButton(stringResource(R.string.legend_cancel), onDismiss, Modifier.fillMaxWidth())
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (row in PALETTE.chunked(6)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (swatch in row) {
                        val chosen = swatch == picked
                        Box(
                            Modifier.weight(1f).aspectRatio(1f).clip(CircleShape).background(swatch)
                                .border(if (chosen) 2.dp else 1.dp, if (chosen) colors.foreground else colors.foreground.copy(alpha = 0.12f), CircleShape)
                                .pressable({
                                    picked = swatch
                                    family = swatch
                                    hex = Legends.hex(swatch)
                                }, shape = CircleShape, pressedScale = 0.9f),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (chosen) AppIcon(R.drawable.ic_check, tint = if (swatch.luminance() > 0.5f) Color.Black else Color.White, size = 16.dp)
                        }
                    }
                    repeat(6 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FieldLabel(stringResource(R.string.legend_shades))
            ShadeRamp(family, picked) { shade ->
                picked = shade
                hex = Legends.hex(shade)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FieldLabel(stringResource(R.string.legend_custom_color))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Canvas(Modifier.size(32.dp).clip(RoundedCornerShape(8.dp))) { drawRoundRect(picked, cornerRadius = CornerRadius(8.dp.toPx())) }
                SetInput(hex, { text ->
                    hex = text
                    Legends.parseHex(text)?.let {
                        picked = it
                        family = it
                    }
                }, Modifier.weight(1f), placeholder = "C03030")
            }
            if (Legends.parseHex(hex) == null) FieldError(stringResource(R.string.legend_invalid))
        }
    }
}

/** [of]'s shades from [Oklch.shades]: perceptually even steps, light to dark, keeping the hue (no white or black). */
@Composable
private fun ShadeRamp(of: Color, picked: Color, onPick: (Color) -> Unit) {
    val colors = appColors
    val shades = remember(of) { com.efira.app.core.Oklch.shades(of.toArgb()).map { Color(0xFF000000.toInt() or it) } }
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.fillMaxWidth().height(40.dp).clip(shape).border(1.dp, colors.foreground.copy(alpha = 0.12f), shape),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        shades.forEach { shade ->
            val shown by animateColorAsState(shade, tween(SHADE_MS), label = "shade")
            Box(
                Modifier.weight(1f).fillMaxHeight().background(shown).pressable({ onPick(shade) }, shape = RectangleShape, pressedScale = 0.92f, wholeTint = true),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.animation.AnimatedVisibility(
                    shade == picked,
                    enter = fadeIn(tween(SHADE_MS)) +
                        scaleIn(tween(SHADE_MS), initialScale = 0.6f),
                    exit = fadeOut(tween(SHADE_MS / 2)),
                ) {
                    AppIcon(R.drawable.ic_check, tint = if (shade.luminance() > 0.5f) Color.Black else Color.White, size = 16.dp)
                }
            }
        }
    }
}

/** Shade colour change and tick animation, ms. */
private const val SHADE_MS = 220

/** The level bars' five steps, then the Material colours (red to grey). */
private val PALETTE: List<Color> = LevelSteps.all + listOf(
    0xFFF44336, 0xFFE91E63, 0xFF9C27B0, 0xFF673AB7, 0xFF3F51B5, 0xFF2196F3, 0xFF03A9F4, 0xFF00BCD4, 0xFF009688, 0xFF4CAF50,
    0xFF8BC34A, 0xFFCDDC39, 0xFFFFEB3B, 0xFFFFC107, 0xFFFF9800, 0xFF795548, 0xFF607D8B, 0xFF9E9E9E, 0xFFFFFFFF,
).map { Color(it) }
