package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.efira.app.R
import com.efira.app.core.Highlight
import com.efira.app.core.HighlightPlace
import com.efira.app.core.Highlights
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.FieldError
import com.efira.app.ui.settings.FieldLabel
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetDialog
import com.efira.app.ui.settings.SetInput
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * Bands and carriers in their own colours, edited as SCell colours are: a tile each, the palette under the open one.
 * [seen]: keys of the SIM's cells now, offered when adding.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HighlightsOption(state: InScope<Highlights>, seen: List<String>, places: Map<HighlightPlace, InScope<Boolean>>) {
    val colors = appColors
    val value = state.value
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
        ScopedTitle(stringResource(R.string.highlight_items), state, Modifier.padding(bottom = 10.dp))
        HighlightTiles(state, seen)
        // Without a highlight the places change nothing.
        AnimatedVisibility(!value.isEmpty, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column {
                ScopedTitle(stringResource(R.string.highlight_places), together(places.values.toList()), Modifier.padding(top = 14.dp, bottom = 8.dp), AppType.sm)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((place, shown) in places) PlaceChip(stringResource(PLACE_NAMES.getValue(place)), shown.value) { shown.set(!shown.value) }
                }
                // The CA matrices take a highlight's colour for the whole carrier, so say so while it shows there.
                AnimatedVisibility(places[HighlightPlace.MATRIX]?.value != false, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppIcon(R.drawable.ic_alert_circle, tint = colors.amber, size = 14.dp, modifier = Modifier.padding(top = 1.dp))
                        RowNote(stringResource(R.string.highlight_matrix_note))
                    }
                }
            }
        }
    }
}

private val PLACE_NAMES = mapOf(
    HighlightPlace.CELLS to R.string.highlight_place_cells,
    HighlightPlace.PANEL to R.string.highlight_place_panel,
    HighlightPlace.MATRIX to R.string.highlight_place_matrix,
    HighlightPlace.CONFIG to R.string.highlight_place_config,
    HighlightPlace.CAPS to R.string.highlight_place_caps,
    HighlightPlace.MAP to R.string.highlight_place_map,
)

/** A place's switch: in the accent while highlights show there. */
@Composable
private fun PlaceChip(name: String, on: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val fill by animateColorAsState(colors.primary.copy(alpha = if (on) 0.12f else 0f), tween(SCC_GLIDE_MS), label = "place-fill")
    val frame by animateColorAsState(if (on) colors.primary.copy(alpha = 0.45f) else colors.input, tween(SCC_GLIDE_MS), label = "place-frame")
    val ink by animateColorAsState(if (on) colors.primary else colors.mutedForeground, tween(SCC_GLIDE_MS), label = "place-ink")
    val shape = RoundedCornerShape(9.dp)
    Box(
        Modifier.semantics { toggleableState = ToggleableState(on) }.pressable(onClick, shape = shape, role = Role.Checkbox).background(fill, shape).border(1.dp, frame, shape)
            .height(32.dp).padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(name, style = AppType.smMedium.copy(fontSize = 13.sp), color = ink, maxLines = 1)
    }
}

@Composable
private fun HighlightTiles(state: InScope<Highlights>, seen: List<String>) {
    val colors = appColors
    val dark = colors.isDark
    val value = state.value
    val items = value.all
    // The tile being edited, by key; null for none.
    var open by remember { mutableStateOf<String?>(null) }
    // The tile fading out after Remove, then dropped from the setting.
    var leaving by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    // Tiles shown when the group opened appear at once; added ones grow in.
    val known = remember { items.mapTo(HashSet()) { it.key } }
    Column {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val cells: List<Highlight?> = items + null
            for (row in cells.chunked(TILES_PER_ROW)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (item in row) {
                        if (item == null) {
                            AddTile(Modifier.weight(1f), stringResource(R.string.highlight_add_item)) { adding = true }
                            continue
                        }
                        key(item.key) {
                            val shown = remember { Animatable(if (item.key in known) 1f else 0f) }
                            LaunchedEffect(Unit) {
                                known += item.key
                                shown.animateTo(1f, tween(TILE_MS))
                            }
                            if (leaving == item.key) {
                                LaunchedEffect(Unit) {
                                    shown.animateTo(0f, tween(TILE_MS))
                                    leaving = null
                                    known -= item.key
                                    state.set(state.value.without(item.key))
                                }
                            }
                            HighlightTile(
                                item, open == item.key, dark,
                                Modifier.weight(1f).graphicsLayer {
                                    alpha = shown.value
                                    scaleX = 0.8f + 0.2f * shown.value
                                    scaleY = scaleX
                                },
                            ) { open = if (open == item.key) null else item.key }
                        }
                    }
                    repeat(TILES_PER_ROW - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        AnimatedVisibility(items.isNotEmpty(), enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            RowNote(stringResource(R.string.highlight_items_hint), Modifier.padding(top = 6.dp))
        }
        val editing = items.firstOrNull { it.key == open }
        AnimatedVisibility(editing != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            // Keeps the last item while the editor folds away.
            var last by remember { mutableStateOf(editing) }
            if (editing != null) last = editing
            last?.let { item ->
                HighlightItemEditor(item, dark, { changed -> state.set(state.value.with(changed)) }) {
                    open = null
                    leaving = item.key
                }
            }
        }
    }
    if (adding) {
        AddHighlightDialog(seen, value.all.mapTo(HashSet()) { it.key }, { key ->
            adding = false
            state.set(state.value.with(Highlight(key, state.value.nextHue())))
            open = key
        }) { adding = false }
    }
}

/** Tiles per row, as the SCell colours' seven. */
private const val TILES_PER_ROW = 7

/** A tile growing in or fading out, ms. */
private const val TILE_MS = 200

/** A band ("B20", "n78") or channel ("1300") as its tile names it. */
private fun tileName(item: Highlight): String = if (item.carrier) item.number.toString() else item.key

/** A band or carrier as the editor and the add dialog name it. */
private fun fullName(key: String): String {
    val item = Highlight(key, 0)
    return when {
        !item.carrier -> key
        item.nr -> "NR-ARFCN ${item.number}"
        else -> "EARFCN ${item.number}"
    }
}

@Composable
private fun HighlightTile(item: Highlight, open: Boolean, dark: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = appColors
    val target = highlightInk(item, dark)
    val ink by animateColorAsState(target, tween(SCC_GLIDE_MS), label = "highlight-tile")
    val name by animateColorAsState(over(target), tween(SCC_GLIDE_MS), label = "highlight-name")
    val shape = RoundedCornerShape(8.dp)
    val label = fullName(item.key)
    Box(
        modifier
            .semantics {
                contentDescription = label
                selected = open
            }
            .pressable(onClick, shape = shape, pressedScale = 0.92f)
            .then(if (open) Modifier.border(2.dp, colors.foreground, shape).padding(4.dp) else Modifier)
            .height(if (open) 28.dp else 36.dp)
            .drawBehind { drawRoundRect(ink, cornerRadius = CornerRadius((if (open) 4.dp else 8.dp).toPx())) },
        contentAlignment = Alignment.Center,
    ) {
        FitText(tileName(item), AppType.xsSemibold, name, Modifier.padding(horizontal = 3.dp))
        if (item.own != null) {
            Box(Modifier.align(Alignment.TopEnd).padding(if (open) 3.dp else 5.dp).size(5.dp).background(name, CircleShape))
        }
    }
}

@Composable
private fun AddTile(modifier: Modifier, description: String, onClick: () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    val edge = colors.mutedForeground.copy(alpha = 0.55f)
    Box(
        modifier
            .semantics { contentDescription = description }
            .pressable(onClick, shape = shape, pressedScale = 0.92f)
            .height(36.dp)
            .drawBehind {
                val width = 1.5.dp.toPx()
                drawRoundRect(
                    edge, cornerRadius = CornerRadius(8.dp.toPx()),
                    style = Stroke(width, pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))),
                    topLeft = androidx.compose.ui.geometry.Offset(width / 2, width / 2),
                    size = androidx.compose.ui.geometry.Size(size.width - width, size.height - width),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(R.drawable.ic_plus, tint = colors.mutedForeground, size = 16.dp)
    }
}

/** One highlight's colour: the SCell palette, a typed colour, back to its default, or removing it. */
@Composable
private fun HighlightItemEditor(item: Highlight, dark: Boolean, onChange: (Highlight) -> Unit, onRemove: () -> Unit) {
    val colors = appColors
    val current = highlightInk(item, dark).toArgb() and 0xFFFFFF
    val auto = highlightInk(item.copy(own = null), dark).toArgb() and 0xFFFFFF
    var asking by remember { mutableStateOf(false) }
    // Picking the default colour of this theme clears the own one, so the other theme keeps its own shade.
    fun pick(rgb: Int) = onChange(item.copy(own = (rgb and 0xFFFFFF).takeIf { it != auto }))
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp).clip(shape).background(colors.muted.copy(alpha = 0.5f)).border(1.dp, colors.input, shape).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(fullName(item.key), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.weight(1f))
            AnimatedVisibility(item.own != null, enter = fadeIn(tween(SCC_GLIDE_MS)), exit = fadeOut(tween(SCC_GLIDE_MS))) {
                SetButton(stringResource(R.string.highlight_auto), { onChange(item.copy(own = null)) }, kind = BtnKind.GHOST, size = BtnSize.SM, icon = R.drawable.ic_undo)
            }
        }
        InkGrid(current, dark, ::pick)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SetButton("%06X".format(current), { asking = true }, Modifier.weight(1f), size = BtnSize.SM, icon = R.drawable.ic_edit)
            SetButton(stringResource(R.string.highlight_remove), onRemove, Modifier.weight(1f), size = BtnSize.SM)
        }
    }
    if (asking) {
        ColorDialog(
            fullName(item.key), opaque(current),
            { color ->
                pick(color.toArgb())
                asking = false
            },
            { asking = false },
        )
    }
}

/** What is typed: a band ([label] null: the word for one), or a channel of LTE or NR. */
private enum class HighlightKind(val label: String?) { BAND(null), EARFCN("EARFCN"), NR_ARFCN("NR-ARFCN") }

/** Adds a band ("B20", "n78") or a carrier (EARFCN or NR-ARFCN): typed, or one of the SIM's cells now ([seen]). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddHighlightDialog(seen: List<String>, taken: Set<String>, onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(HighlightKind.BAND) }
    val carriers = kind != HighlightKind.BAND
    val nr = kind == HighlightKind.NR_ARFCN
    val typed = if (carriers) Highlights.typedChannel(text, nr) else Highlights.typedBand(text)
    val ready = typed != null && typed !in taken
    SetDialog(
        stringResource(R.string.highlight_add_item), null, onDismiss,
        footer = {
            SetButton(stringResource(R.string.highlight_add), { typed?.let(onAdd) }, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY, enabled = ready)
            SetButton(stringResource(R.string.legend_cancel), onDismiss, Modifier.fillMaxWidth())
        },
    ) {
        // Bands first, then the channels.
        val offered = seen.filter { it !in taken }.sortedBy { Highlight(it, 0).carrier }
        if (offered.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FieldLabel(stringResource(R.string.highlight_seen))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (key in offered) SetButton(fullName(key), { onAdd(key) }, size = BtnSize.SM)
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val band = stringResource(R.string.highlight_band)
            Segmented(HighlightKind.entries.map { Segment(it, it.label ?: band) }, kind, {}, onPick = { kind = it })
            SetInput(
                text, { text = it }, autoFocus = true, placeholder = if (!carriers) "B20, n78" else if (nr) "636666" else "1300",
                keyboardType = if (carriers) KeyboardType.Number else KeyboardType.Text, onAction = { if (ready) typed?.let(onAdd) },
            )
            when {
                text.isBlank() -> {}
                typed == null -> FieldError(stringResource(if (carriers) R.string.highlight_not_channel else R.string.highlight_not_band))
                typed in taken -> FieldError(stringResource(R.string.highlight_taken))
            }
        }
    }
}
