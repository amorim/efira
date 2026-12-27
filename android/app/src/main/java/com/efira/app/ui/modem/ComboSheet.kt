package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import com.efira.app.R
import com.efira.app.modem.qc.CaCombo
import com.efira.app.modem.qc.ComboRate
import com.efira.app.modem.qc.ComboSort
import com.efira.app.modem.qc.Qam1024
import com.efira.app.modem.qc.TddFrames
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * The combinations as a monospace sheet: a summary (max carriers, layers and MHz of layers per direction, modulations,
 * peak rate via ComboRate), then one line per combination. From four carriers on, the layer superscripts get their sum
 * ("²²²²²²²² (16)"). Sorting uses ComboSort (largest first, again to reverse); the row number stays the list's.
 *
 * [alone]: the list is of single bands (CapabilityCombos.Overview.bands), whose DL modulation is raised as the uplink's is.
 */
@Composable
internal fun ColumnScope.ComboSheet(rows: List<IndexedValue<CaCombo>>, scroll: LazyListState, look: ComboLook, fold: ComboFold? = null, alone: Boolean = false) {
    val colors = appColors
    val up = ModemInk.up
    val mono = AppType.mono.copy(fontSize = 12.sp, lineHeight = 18.sp)
    // TDD frames and 1024-QAM for the rates; a choice in TddSheet or Qam1024Sheet recomputes them.
    val frames = PeakChoices.current()
    val summary = remember(rows, frames) { ComboRate.summary(rows.map { it.value }) }
    val rates = remember(rows, frames) { rows.associate { it.index to ComboShareText.peak(it.value) } }
    val tddBands = remember(rows) { tddBands(rows.map { it.value }) }
    var tddOpen by remember { mutableStateOf(false) }
    val combos = remember(rows) { rows.map { it.value } }
    val qam1024 = remember(combos) { hasQam1024(combos) }
    var qamOpen by remember { mutableStateOf(false) }
    val sheet = mono.copy(lineHeight = 20.sp, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
    val mhz = stringResource(R.string.modem_caps_mhz)
    // Sort order is shared across lists (ComboLook): chosen for LTE CA, it stays for EN-DC.
    val sort = look.sort
    val descending = look.descending
    val sorted = remember(rows, sort, descending, frames) { sort.sort(rows, descending) }
    // After a re-sort, scroll to the top; the row in view would otherwise keep its place far down.
    LaunchedEffect(sort, descending) {
        scroll.scrollToItem(0)
        fold?.open()
    }
    val onSort = { by: ComboSort -> look.sortBy(by) }
    // No rows: the count above says so, and a summary of zeros would only take space.
    if (rows.isEmpty()) return
    // The summary collapses with the header (ComboFold); the column headers stay.
    Column(Modifier.fillMaxWidth().folding(fold)) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 8.dp)) {
            // Where the "↑" column starts: past the longest downlink value, up to "1024/256-QAM" (UE Capability).
            val dlQam = qam(summary.dlQam)
            val width = maxOf(DOWN_WIDTH, dlQam.length + 1)
            if (!alone) SheetLine(sheet, stringResource(R.string.modem_caps_sheet_carriers), "${summary.dlCarriers}×CA", "${summary.ulCarriers}×CA", width)
            // Lists without layers from the modem (0xB0CD version 24) give no basis for layers, capacity or rates.
            fun said(value: Int, text: String) = if (value > 0) text else "—"
            SheetLine(sheet, stringResource(R.string.modem_caps_layers), said(summary.dlLayers, "${summary.dlLayers}"), said(summary.ulLayers, "${summary.ulLayers}"), width)
            SheetLine(sheet, stringResource(R.string.modem_caps_sheet_capacity), said(summary.dlCapacity, mhz.format(summary.dlCapacity)), said(summary.ulCapacity, mhz.format(summary.ulCapacity)), width)
            SheetLine(sheet, stringResource(R.string.modem_caps_sheet_modulation), dlQam, qam(summary.ulQam), width)
            SheetLine(sheet, stringResource(R.string.modem_caps_sheet_peak), said(summary.dlLayers, ComboRate.short(summary.dlPeak)), said(summary.ulLayers, ComboRate.short(summary.ulPeak)), width)
            if (tddBands.isNotEmpty()) {
                // The TDD frames used for TDD peak rates.
                val titles = remember(tddBands, frames) { tddBands.map { TddFrames.of(it).title }.distinct().joinToString(", ") }
                Row(Modifier.fillMaxWidth().pressable({ tddOpen = true }, shape = RoundedCornerShape(6.dp), pressedScale = 0.98f)) {
                    Text(stringResource(R.string.modem_caps_tdd), style = sheet, color = colors.mutedForeground, modifier = Modifier.width(96.dp))
                    Text(titles, style = sheet, color = ModemInk.nr, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Text(" ›", style = sheet, color = ModemInk.nr)
                }
            }
            if (qam1024) {
                // Which carriers marked for 1024-QAM the peak rates count so.
                Row(Modifier.fillMaxWidth().pressable({ qamOpen = true }, shape = RoundedCornerShape(6.dp), pressedScale = 0.98f)) {
                    Text(stringResource(R.string.modem_caps_qam1024), style = sheet, color = colors.mutedForeground, modifier = Modifier.width(96.dp))
                    AnimatedContent(Qam1024.use, transitionSpec = { fadeIn(tween(200, delayMillis = 60)) togetherWith fadeOut(tween(140)) }, label = "qam1024-use") { use ->
                        Text(stringResource(qam1024Title(use)) + " ›", style = sheet, color = ModemInk.nr, maxLines = 1)
                    }
                }
            }
        }
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
    }
    TddSheet(tddOpen, { tddOpen = false }, tddBands)
    Qam1024Sheet(qamOpen, { qamOpen = false }, combos)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
        SortHead("#", ComboSort.NUMBER, sort, descending, onSort, mono, Modifier.width(NUMBER))
        SortHead(stringResource(R.string.modem_caps_sheet_dl), ComboSort.DOWN, sort, descending, onSort, mono, Modifier.weight(1f))
        SortHead(stringResource(R.string.modem_caps_sheet_layers), ComboSort.LAYERS, sort, descending, onSort, mono, Modifier.width(LAYERS), end = true)
        SortHead(stringResource(R.string.modem_caps_sheet_peak), ComboSort.PEAK, sort, descending, onSort, mono, Modifier.width(RATE), end = true)
        SortHead("UL", ComboSort.UP, sort, descending, onSort, mono, Modifier.width(UPLINK).padding(start = UPLINK_INSET))
    }
    val nr = ModemInk.nr
    val tdd = ModemInk.second
    val value = ModemInk.value
    val stripe = colors.foreground.copy(alpha = 0.03f)
    val highlights = LocalHighlights.current
    LazyColumn(
        Modifier.weight(1f, fill = false).then(if (fold != null) Modifier.nestedScroll(fold.connection) else Modifier),
        state = scroll, contentPadding = PaddingValues(bottom = LocalCapsBottom.current),
    ) {
        itemsIndexed(sorted, key = { _, row -> row.index }) { line, (index, combo) ->
            Row(
                Modifier.fillMaxWidth().background(if (line % 2 == 1) stripe else Color.Transparent).padding(horizontal = 16.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${index + 1}", style = mono, color = colors.mutedForeground.copy(alpha = 0.7f), modifier = Modifier.width(NUMBER))
                Text(sheetDown(combo, value, nr, tdd, colors.mutedForeground, highlights, alone), style = mono, modifier = Modifier.weight(1f))
                Text(ComboShareText.streams(combo), style = mono, color = value, textAlign = TextAlign.End, modifier = Modifier.width(LAYERS))
                Text(rates[index].orEmpty(), style = mono, color = colors.mutedForeground, textAlign = TextAlign.End, modifier = Modifier.width(RATE))
                // Wraps between bands like the downlink: a single line drops bands that don't fit whole (an SM8850's
                // 2T2T uplinks "n28A²·²⁵⁶ n78A²·²⁵⁶" keep only the first).
                Text(sheetUp(combo, up, colors.mutedForeground, highlights), style = mono, modifier = Modifier.width(UPLINK).padding(start = UPLINK_INSET))
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

private val NUMBER = 36.dp
private val RATE = 44.dp
private val LAYERS = 24.dp
private val UPLINK = 104.dp
private val UPLINK_INSET = 14.dp

/** Characters per downlink value in the sheet lines, trailing space included. */
private const val DOWN_WIDTH = 12

/**
 * A sortable column header ([modifier]: the column's width): text-coloured while active, with a chevron down (largest
 * first) or up, placed before a right-aligned header ([end]) so its word stays over the figures.
 */
@Composable
private fun SortHead(
    label: String,
    by: ComboSort,
    sort: ComboSort,
    descending: Boolean,
    onSort: (ComboSort) -> Unit,
    style: TextStyle,
    modifier: Modifier,
    end: Boolean = false,
) {
    val colors = appColors
    val active = by == sort
    val ink = if (active) colors.foreground else colors.mutedForeground
    val turn by animateFloatAsState(if (descending) 0f else 180f, tween(200), label = "combo-sort")
    Row(
        modifier.pressable({ onSort(by) }, shape = RoundedCornerShape(6.dp), pressedScale = 0.96f).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp, if (end) Alignment.End else Alignment.Start),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val chevron = @Composable { AppIcon(R.drawable.ic_arrow_down, Modifier.rotate(turn), tint = ink, size = 11.dp) }
        if (active && end) chevron()
        Text(label, style = style, color = ink, maxLines = 1)
        if (active && !end) chevron()
    }
}

/** "256-QAM", "256/64-QAM", "1024/256-QAM". */
private fun qam(list: List<Int>): String = if (list.isEmpty()) "—" else list.joinToString("/") + "-QAM"

/** "Carriers   ↓ 4×CA        ↑ 2×CA": a value per direction, the downlink one [width] characters wide. */
@Composable
private fun SheetLine(style: TextStyle, label: String, down: String, upValue: String, width: Int) {
    val colors = appColors
    Row {
        Text(label, style = style, color = colors.mutedForeground, modifier = Modifier.width(96.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.mutedForeground)) { append("↓ ") }
                withStyle(SpanStyle(color = ModemInk.value)) { append(down.padEnd(width)) }
                withStyle(SpanStyle(color = colors.mutedForeground)) { append("↑ ") }
                withStyle(SpanStyle(color = ModemInk.up)) { append(upValue) }
            },
            style = style,
        )
    }
}

/**
 * "1A⁴ 3C⁴⁴ n78A⁴₁₀₀": NR in the NR colour, TDD in the second one, layers raised, a band's width lowered where given; with
 * [qam] the modulation beside the layers: "1A²·⁶⁴₂₀".
 */
private fun sheetDown(combo: CaCombo, ink: Color, nr: Color, tdd: Color, muted: Color, highlights: HighlightInks, qam: Boolean): AnnotatedString = buildAnnotatedString {
    combo.downBands.forEachIndexed { index, band ->
        if (index > 0) append(" ")
        val color = when {
            band.nr -> nr
            ComboRate.tdd(band.band) -> tdd
            else -> ink
        }
        withStyle(SpanStyle(color = highlights.tint(color, bandKey(band)))) { append(band.name + band.dlClass) }
        val raised = if (qam) listOf(ComboShareText.downLayers(band), "${ComboRate.dlQam(band, 0)}").filter { it.isNotEmpty() }.joinToString("·") else ComboShareText.downLayers(band)
        withStyle(SpanStyle(color = muted, fontSize = 9.sp, baselineShift = BaselineShift.Superscript)) { append(raised) }
        // Lowered slightly, not a full subscript, which hangs below the line and makes the row taller.
        if (band.dlMhz.isNotEmpty()) withStyle(SpanStyle(color = muted, fontSize = 9.sp, baselineShift = BaselineShift(-0.15f))) { append(band.mhzText) }
    }
}

/** "3A²⁵⁶ n78A²·²⁵⁶": each uplink band, raised: its layers when more than one, and the modulation the modem reports. */
private fun sheetUp(combo: CaCombo, ink: Color, muted: Color, highlights: HighlightInks): AnnotatedString = buildAnnotatedString {
    val up = combo.bands.filter { it.ulClass != null }
    if (up.isEmpty()) {
        withStyle(SpanStyle(color = muted)) { append("—") }
        return@buildAnnotatedString
    }
    up.forEachIndexed { index, band ->
        if (index > 0) append(" ")
        withStyle(SpanStyle(color = highlights.tint(ink, bandKey(band)))) { append(band.name + band.ulClass) }
        val layers = if (band.ulLayers.any { it > 1 } || band.ulLayers.size >= 4) ComboShareText.layers(band.ulLayers) else ""
        val raised = listOf(layers, band.ulQamText).filter { it.isNotEmpty() }.joinToString("·")
        if (raised.isNotEmpty()) withStyle(SpanStyle(color = muted, fontSize = 8.sp, baselineShift = BaselineShift.Superscript, letterSpacing = (-0.2).sp)) { append(raised) }
    }
}

/** A combination band's highlight key: a highlighted band takes its colour in place of NR's, TDD's or the uplink's. */
internal fun bandKey(band: com.efira.app.modem.qc.ComboBand): String? =
    if (band.nr) com.efira.app.core.Highlights.nrBand(band.band) else com.efira.app.core.Highlights.lteBand(band.band)
