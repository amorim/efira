package com.efira.app.ui.modem

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.Oklch
import com.efira.app.core.SCC_STEPS
import com.efira.app.core.SccColors
import com.efira.app.core.SccTemplate
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/** Editor for SCell colours. Templates keep the changes made over them; a reset is undoable until the next change. */
@Composable
internal fun SccInkOption(state: InScope<SccColors>) {
    val colors = appColors
    val dark = colors.isDark
    val value = state.value
    // The SCell being edited; 0 for none.
    var open by remember { mutableIntStateOf(0) }
    // Colours removed by the last reset, kept for undo until the next change.
    var taken by remember { mutableStateOf<SccColors?>(null) }
    val inks = rememberSccGlide(value)
    val name = stringResource(value.template.title)
    fun set(changed: SccColors) {
        taken = null
        state.set(changed)
    }
    ScopedStackedRow(stringResource(R.string.modem_scc_ink), state) {
        Column {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (slot in 1..SCC_STEPS) {
                    SccSwatch(slot, value, inks, open == slot, Modifier.weight(1f)) { open = if (open == slot) 0 else slot }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.modem_scc_hint), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f).padding(end = 8.dp))
                val before = taken
                if (value.changed()) {
                    SetButton(
                        stringResource(R.string.modem_scc_back, name),
                        {
                            taken = value
                            state.set(value.reset())
                        },
                        size = BtnSize.SM, icon = R.drawable.ic_undo,
                    )
                } else if (before != null && before.template == value.template) {
                    SetButton(stringResource(R.string.modem_scc_undo), { set(before) }, kind = BtnKind.GHOST, size = BtnSize.SM, icon = R.drawable.ic_undo)
                }
            }
            AnimatedVisibility(open != 0, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                // Keeps the last SCell while the editor folds away.
                var shown by remember { mutableIntStateOf(open) }
                if (open != 0) shown = open
                SccSlotEditor(shown, value, name, dark, ::set)
            }
            Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (line in SccTemplate.entries.chunked(TEMPLATES_PER_ROW)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (each in line) {
                            SccTile(each, value, Modifier.weight(1f)) { if (each != value.template) set(value.copy(template = each)) }
                        }
                    }
                }
            }
        }
    }
}

private const val TEMPLATES_PER_ROW = 4

@get:StringRes
private val SccTemplate.title: Int
    get() = when (this) {
        SccTemplate.AURORA -> R.string.modem_scc_aurora
        SccTemplate.OCEAN -> R.string.modem_scc_ocean
        SccTemplate.ICE -> R.string.modem_scc_ice
        SccTemplate.MEADOW -> R.string.modem_scc_meadow
        SccTemplate.EMBER -> R.string.modem_scc_ember
        SccTemplate.SUNSET -> R.string.modem_scc_sunset
        SccTemplate.RAINBOW -> R.string.modem_scc_rainbow
        SccTemplate.ONE -> R.string.modem_scc_ink_one
    }

/** Black or white, whichever contrasts more with [ink]. */
internal fun over(ink: Color): Color = if (ink.luminance() > 0.22f) Color.Black else Color.White

@Composable
private fun SccSwatch(slot: Int, value: SccColors, inks: SccGlide, open: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = appColors
    val number by animateColorAsState(over(opaque(value.rgb(slot, colors.isDark))), tween(SCC_GLIDE_MS), label = "scc-number")
    val shape = RoundedCornerShape(8.dp)
    val label = stringResource(R.string.modem_scc_slot, slot)
    Box(
        modifier
            .semantics {
                contentDescription = label
                selected = open
            }
            .pressable(onClick, shape = shape, pressedScale = 0.92f)
            .then(if (open) Modifier.border(2.dp, colors.foreground, shape).padding(4.dp) else Modifier)
            .height(if (open) 28.dp else 36.dp)
            .drawBehind { drawRoundRect(inks[slot], cornerRadius = CornerRadius((if (open) 4.dp else 8.dp).toPx())) },
        contentAlignment = Alignment.Center,
    ) {
        Text("$slot", style = AppType.xsSemibold, color = number, maxLines = 1)
        if (value.own(slot) != null) {
            Box(Modifier.align(Alignment.TopEnd).padding(if (open) 3.dp else 5.dp).size(5.dp).background(number, CircleShape))
        }
    }
}

/**
 * One SCell's colours. The palette holds only colours legible as text on the theme; a gradient between the first and
 * last SCell is offered once either has a custom colour; clearing a custom colour restores the template's.
 */
@Composable
private fun SccSlotEditor(slot: Int, value: SccColors, template: String, dark: Boolean, onChange: (SccColors) -> Unit) {
    val colors = appColors
    val current = value.rgb(slot, dark)
    var asking by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp).clip(shape).background(colors.muted.copy(alpha = 0.5f)).border(1.dp, colors.input, shape).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.modem_scc_slot, slot), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.weight(1f))
            if (value.own(slot) != null) {
                SetButton(
                    stringResource(R.string.modem_scc_as_template, template), { onChange(value.without(slot)) },
                    kind = BtnKind.GHOST, size = BtnSize.SM, icon = R.drawable.ic_undo,
                )
            }
        }
        InkGrid(current, dark) { rgb -> onChange(value.with(slot, rgb)) }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SetButton("%06X".format(current), { asking = true }, Modifier.weight(1f), size = BtnSize.SM, icon = R.drawable.ic_edit)
            SetButton(stringResource(R.string.modem_scc_all), { onChange(value.all(current)) }, Modifier.weight(1f), size = BtnSize.SM)
            if (value.own(1) != null || value.own(SCC_STEPS) != null) {
                SetButton(stringResource(R.string.modem_scc_blend), { onChange(value.blended(dark)) }, Modifier.weight(1f), size = BtnSize.SM)
            }
        }
    }
    if (asking) {
        ColorDialog(
            stringResource(R.string.modem_scc_slot, slot), opaque(current),
            { color ->
                onChange(value.with(slot, color.toArgb()))
                asking = false
            },
            { asking = false },
        )
    }
}

/** The SCell palette ([sccInks]) as circles to tap, [current] (0xRRGGBB) ticked; band and carrier highlights use it too. */
@Composable
internal fun InkGrid(current: Int, dark: Boolean, onPick: (Int) -> Unit) {
    val colors = appColors
    val inks = remember(dark) { sccInks(dark) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (shade in inks) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (rgb in shade) {
                    val chosen = rgb == (current and 0xFFFFFF)
                    val ink = opaque(rgb)
                    Box(
                        Modifier.weight(1f).aspectRatio(1f)
                            .semantics { contentDescription = "%06X".format(rgb); selected = chosen }
                            .pressable({ onPick(rgb) }, shape = CircleShape, pressedScale = 0.88f)
                            .background(ink, CircleShape)
                            .border(if (chosen) 2.dp else 1.dp, if (chosen) colors.foreground else colors.foreground.copy(alpha = 0.12f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (chosen) AppIcon(R.drawable.ic_check, tint = over(ink), size = 14.dp)
                    }
                }
            }
        }
    }
}

/** SCell palette for the theme in OKLCH: a row per shade, a column per hue, greys last. */
internal fun sccInks(dark: Boolean): List<List<Int>> {
    val shades = if (dark) listOf(0.92f to 0.07f, 0.83f to 0.14f, 0.74f to 0.18f, 0.65f to 0.21f) else listOf(0.60f to 0.14f, 0.52f to 0.17f, 0.44f to 0.18f, 0.35f to 0.14f)
    return shades.map { (lightness, chroma) -> SCC_HUES.map { Oklch.rgb(lightness, chroma, it) } + Oklch.rgb(lightness, 0f, 0f) }
}

/** OKLCH hues: red, orange, yellow, green, cyan, blue, violet, pink. */
private val SCC_HUES = listOf(22f, 55f, 95f, 145f, 200f, 255f, 305f, 350f)

@Composable
private fun SccTile(template: SccTemplate, value: SccColors, modifier: Modifier, onClick: () -> Unit) {
    val colors = appColors
    val picked = template == value.template
    val changed = value.changed(template)
    val inks = rememberSccGlide(value, template)
    val fill by animateColorAsState(colors.primary.copy(alpha = if (picked) 0.1f else 0f), tween(SCC_GLIDE_MS), label = "scc-tile")
    val frame by animateColorAsState(if (picked) colors.primary.copy(alpha = 0.7f) else colors.input, tween(SCC_GLIDE_MS), label = "scc-frame")
    val changedNote = stringResource(R.string.customize_changed)
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier
            .semantics {
                selected = picked
                if (changed) stateDescription = changedNote
            }
            .pressable(onClick, shape = shape, role = Role.RadioButton, pressedScale = 0.97f)
            .clip(shape)
            .background(fill)
            .border(if (picked) 1.5.dp else 1.dp, frame, shape)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(4.dp))) {
            val step = size.width / SCC_STEPS
            for (slot in 1..SCC_STEPS) drawRect(inks[slot], Offset(step * (slot - 1), 0f), Size(step + 1f, size.height))
        }
        Row(Modifier.fillMaxWidth().height(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(template.title), style = AppType.xsSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            AnimatedVisibility(changed, enter = fadeIn(tween(SCC_GLIDE_MS)), exit = fadeOut(tween(SCC_GLIDE_MS))) { Box(Modifier.size(5.dp).background(colors.foreground, CircleShape)) }
        }
    }
}
