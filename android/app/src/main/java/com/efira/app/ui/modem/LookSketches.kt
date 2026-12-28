package com.efira.app.ui.modem

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.util.lerp
import com.efira.app.R
import com.efira.app.core.CellsHead
import com.efira.app.core.Highlight
import com.efira.app.core.HighlightPlace
import com.efira.app.core.Highlights
import com.efira.app.core.ListOrder
import com.efira.app.core.MessagePane
import com.efira.app.core.NamesSide
import com.efira.app.core.PciFormat
import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat

// The customization's previews. Each draws a ModemCustom: what it shows is what the setting does on the page.

// ───────────────────────────── Cells ─────────────────────────────

/** The serving panel (on a page only), the head over the table and the table, with made-up cells. */
@Composable
internal fun CellsSketch(look: ModemCustom, modifier: Modifier = Modifier) {
    val head = rememberMorph(look.cellsHead)
    val pci = rememberMorph(look.pci)
    val ids = rememberMorph(look.ids)
    val dense = rememberGlide(look.rows.dense)
    val shade = rememberGlide(look.rows.shade)
    val beams = rememberGlide(look.rows.beams)
    val most = look.rows.lte.let { if (it <= 0) TABLE_CELLS.size else it.coerceAtMost(TABLE_CELLS.size) }
    val rows = animateFloatAsState(most.toFloat(), tween(MORPH_MS, easing = FastOutSlowInEasing), label = "rows")
    Sketch(modifier, fade = true) {
        // The panel unfolds as the tile grows into the page's preview.
        val open = between(height, 126f, 176f)
        var y = SKETCH_EDGE
        faded(open) { panel(y, pci, ids) }
        y += (PANEL + SKETCH_GAP) * open
        head.each { kind, part -> faded(part) { head(kind, y) } }
        y += head.mix(::headRoom)
        table(y, pci, rows.value, dense.value, shade.value, beams.value)
    }
}

private const val PANEL = 33f

private fun Pen.panel(top: Float, pci: Morph<PciFormat>, ids: Morph<IdFormats>) {
    card(top, PANEL)
    val weights = floatArrayOf(0.85f, 0.8f, 1.15f, 1.1f)
    val inner = width - 2 * SKETCH_EDGE - 12f
    val total = weights.sum()
    var x = SKETCH_EDGE + 6f
    weights.forEachIndexed { index, weight ->
        val wide = inner * weight / total
        val middle = x + wide / 2
        fun cell(name: String, value: String) {
            text(name, middle, top + 10f, 8.5f, colors.mutedForeground, 400)
            text(value, middle, top + 22.5f, 11f, ink(0.92f), 600)
        }
        when (index) {
            0 -> pci.each { format, part -> faded(part) { cell("PCI", format.id(Rat.LTE, TABLE_CELLS[0].pci)) } }
            1 -> ids.each { formats, part -> faded(part) { cell(formats.areaLabel(Rat.LTE), formats.area(Rat.LTE, SAMPLE_TAC)) } }
            2 -> ids.each { formats, part -> faded(part) { cell(formats.cellLabel(Rat.LTE), formats.cell(Rat.LTE, SAMPLE_ECI)) } }
            else -> {
                text("RSRP", middle, top + 10f, 8.5f, colors.mutedForeground, 400)
                bar(x + 5f, top + 22.5f, wide - 10f, 10f, 0.62f, LevelSteps.good)
            }
        }
        x += wide
    }
}

/** The room a head takes, the gap under it included. */
private fun headRoom(kind: CellsHead): Float = when (kind) {
    CellsHead.CENTRED, CellsHead.WIDE -> 50f + SKETCH_GAP
    CellsHead.TILES -> 47f + SKETCH_GAP
    CellsHead.COMPACT -> 26f + SKETCH_GAP
    CellsHead.OFF -> 0f
}

private fun Pen.head(kind: CellsHead, top: Float) {
    if (kind == CellsHead.OFF) return
    card(top, headRoom(kind) - SKETCH_GAP)
    val edge = SKETCH_EDGE + 6f
    val inner = width - 2 * edge
    val levels = listOf(0.82f to LevelSteps.excellent, 0.55f to LevelSteps.good, 0.3f to LevelSteps.good)
    when (kind) {
        CellsHead.CENTRED, CellsHead.WIDE -> {
            val whole = kind == CellsHead.WIDE
            val names = width * (if (whole) 0.45f else 0.4f)
            val values = names + 8f
            val room = if (whole) width - edge - 4f - values else width * 0.34f
            var y = top + 9.5f
            listOf(0.13f, 0.17f, 0.12f, 0.1f).forEachIndexed { index, name ->
                word(names - width * name, y, width * name)
                if (index < 2) word(values + room * 0.25f, y, room * 0.5f, ink(0.5f)) else levels[index - 2].let { (part, color) -> bar(values, y, room, 7f, part, color) }
                y += 10.4f
            }
        }
        CellsHead.TILES -> for (line in 0..1) {
            val count = if (line == 0) 4 else 3
            val wide = (inner - (count - 1) * 6f) / count
            for (index in 0 until count) {
                val x = edge + index * (wide + 6f)
                val y = top + 8f + line * 20f
                word(x + wide * 0.28f, y, wide * 0.44f)
                if (line == 0) word(x + wide * 0.18f, y + 8.5f, wide * 0.64f, ink(0.5f)) else levels[index].let { (part, color) -> bar(x, y + 9f, wide, 8f, part, color) }
            }
        }
        CellsHead.COMPACT -> {
            word(width * 0.24f, top + 7.5f, width * 0.52f, ink(0.5f))
            val wide = (inner - 12f) / 3
            levels.forEachIndexed { index, (part, color) -> bar(edge + index * (wide + 6f), top + 17f, wide, 7f, part, color) }
        }
        CellsHead.OFF -> Unit
    }
}

/** A made-up cell: its role, its PCI ([linked]: heard on two beams) and how full its bars are. */
private class TableCell(val role: String, val pci: Int, val rsrp: Float, val rsrq: Float, val sinr: Float, val linked: Boolean = false) {
    val used: Boolean get() = role != "N"
}

private val TABLE_CELLS = listOf(
    TableCell("P", 503, 0.8f, 0.6f, 0.7f, linked = true), TableCell("S1", 12, 0.62f, 0.5f, 0.5f), TableCell("S2", 494, 0.5f, 0.52f, 0.4f),
    TableCell("N", 77, 0.46f, 0.4f, 0f), TableCell("N", 503, 0.44f, 0.36f, 0f, linked = true), TableCell("N", 210, 0.35f, 0.3f, 0f), TableCell("N", 402, 0.3f, 0.25f, 0f),
    TableCell("N", 121, 0.26f, 0.3f, 0f), TableCell("N", 8, 0.2f, 0.2f, 0f), TableCell("N", 333, 0.16f, 0.22f, 0f), TableCell("N", 45, 0.12f, 0.16f, 0f),
)

private const val SAMPLE_TAC = 49401
/** eNB 105005, cell 21. */
private const val SAMPLE_ECI = 26_881_301L

private fun stepOf(part: Float): Color = when {
    part >= 0.64f -> LevelSteps.excellent
    part >= 0.52f -> LevelSteps.good
    part >= 0.38f -> LevelSteps.fair
    part >= 0.24f -> LevelSteps.poor
    else -> LevelSteps.bad
}

private fun Pen.table(top: Float, pci: Morph<PciFormat>, rows: Float, dense: Float, shade: Float, beams: Float) {
    val tall = lerp(16f, 11.5f, dense)
    val left = SKETCH_EDGE
    val wide = width - 2 * SKETCH_EDGE
    val whole = rows * tall + 3f
    card(top, whole)
    val band = width * 0.09f
    val channel = width * 0.12f
    val id = width * 0.17f
    val start = left + 26f
    val bars = start + band + channel + id + 4f
    val bar = (width - left - 8f - bars - 8f) / 3
    within(left, top, wide, whole) {
        TABLE_CELLS.forEachIndexed { index, cell ->
            val y = top + 1.5f + index * tall
            if (y > height) return@forEachIndexed
            // The rows past the limit fade as the table shortens over them.
            faded((rows - index).coerceIn(0f, 1f)) {
                val middle = y + tall / 2
                if (cell.used) faded(shade) { box(left, if (index == 0) top else y, wide, if (index == 0) tall + 1.5f else tall, 0f, ink(0.09f)) }
                if (index > 0) faded(1f - dense) { rule(y, left, width - left) }
                val strength = if (cell.used) 0.92f else 0.52f
                text(cell.role, left + 13f, middle, 8.5f, ink(strength), if (cell.used) 700 else 500)
                word(start + band * 0.2f, middle, band * 0.6f, ink(strength * 0.55f))
                word(start + band + channel * 0.12f, middle, channel * 0.76f, ink(strength * 0.55f))
                val at = start + band + channel + id / 2
                if (cell.linked) faded(beams) { box(at - id / 2 + 3f, middle - 5.5f, id - 6f, 11f, 3f, colors.primary.copy(alpha = 0.27f)) }
                pci.each { format, part ->
                    val name = format.id(Rat.LTE, cell.pci)
                    val weight = if (cell.used) 600 else 400
                    faded(part) {
                        if (!cell.linked) text(name, at, middle, 8.5f, ink(strength), weight)
                        else {
                            faded(1f - beams) { text(name, at, middle, 8.5f, ink(strength), weight) }
                            faded(beams) { text(name, at, middle, 8.5f, colors.primary, weight) }
                        }
                    }
                }
                listOf(cell.rsrp, cell.rsrq, cell.sinr).forEachIndexed { column, part -> bar(bars + column * (bar + 4f), middle, bar, 7f, part, stepOf(part)) }
            }
        }
    }
}

// ───────────────────────────── Pages and charts ─────────────────────────────

/** A page's title and matrix beside a throughput chart. */
@Composable
internal fun PagesSketch(look: ModemCustom, modifier: Modifier = Modifier) {
    val left = rememberGlide(look.namesSide == NamesSide.LEFT)
    val dense = rememberGlide(look.densePages)
    val voice = rememberGlide(look.titleVoice)
    val gps = rememberGlide(look.titleGps)
    val gpsOff = iconPaths(R.drawable.ic_gps_off)
    val steps = rememberGlide(look.chart.steps)
    val fill = rememberGlide(look.chart.fill)
    val scc = rememberSccGlide(look.sccInk)
    Sketch(modifier) {
        val wide = grown
        val half = (width - 2 * SKETCH_EDGE - lerp(6f, 7f, wide)) / 2
        page(half, wide, left.value, dense.value, voice.value, gps.value, gpsOff, scc[1])
        chart(width - SKETCH_EDGE - half, half, wide, steps.value, fill.value)
    }
}

/** The names' widths as shares of the matrix, the widest third. */
private val NAMES = floatArrayOf(0.26f, 0.18f, 0.32f, 0.22f, 0.27f, 0.15f, 0.29f, 0.2f, 0.25f, 0.3f, 0.19f, 0.24f)

private fun Pen.page(half: Float, wide: Float, left: Float, dense: Float, voice: Float, gps: Float, gpsOff: IconPaths, second: Color) {
    val x = SKETCH_EDGE
    val small = lerp(7f, 8.5f, wide)
    val line = SKETCH_EDGE + lerp(14.5f, 20f, wide)
    text("LTE", x + 3f, SKETCH_EDGE + lerp(5f, 7f, wide), lerp(9.5f, 12.5f, wide), ink(0.95f), 700, Hang.START)
    val network = lerp(26f, 34f, wide)
    word(x + 3f, line, network, ink(0.3f))
    val after = x + 3f + network + 4f
    faded(voice) { text("VoLTE", after, line, small, colors.mutedForeground, 600, Hang.START) }
    val mark = small + 1f
    faded(gps) { icon(gpsOff, after + mark / 2 + (widthOf("VoLTE", small, 600) + 3f) * voice, line, mark, colors.amber) }
    val top = SKETCH_EDGE + lerp(21f, 28f, wide)
    card(top, height - SKETCH_EDGE - top, x, half)
    val inner = x + 6f
    val item = lerp(5f, 7f, wide)
    val step = lerp(lerp(9.5f, 13.5f, wide), lerp(7f, 9.5f, wide), dense)
    val names = lerp(half * 0.42f, half * NAMES.max() + 2f, left)
    val values = inner + names + 4f
    val column = (half - 12f - names - 4f - 4f) / 2
    val fills = arrayOf(floatArrayOf(0.7f, 0.5f), floatArrayOf(0.45f, 0.6f), floatArrayOf(0.8f, 0.35f))
    val inks = listOf(LevelSteps.good, LevelSteps.poor, AmountBlue)
    var y = top + 6f + item / 2
    var index = 0
    while (y + item / 2 < height - SKETCH_EDGE - 3f && index < NAMES.size) {
        val name = NAMES[index] * half
        word(lerp(inner + names - name, inner, left), y, name)
        val kind = index % 4
        for (carrier in 0..1) {
            val at = values + carrier * (column + 4f)
            if (kind == 0) word(at + column * 0.2f, y, column * 0.6f, if (carrier == 0) ink(0.5f) else second)
            else bar(at, y, column, item, fills[kind - 1][carrier], inks[kind - 1])
        }
        y += step
        index++
    }
}

private val CHART_DOWN = floatArrayOf(0.12f, 0.2f, 0.55f, 0.48f, 0.72f, 0.9f, 0.7f, 0.78f, 0.5f, 0.62f, 0.6f)
private val CHART_UP = floatArrayOf(0.05f, 0.1f, 0.14f, 0.2f, 0.12f, 0.22f, 0.3f, 0.2f, 0.24f, 0.16f, 0.2f)

private fun Pen.chart(x: Float, wide: Float, page: Float, steps: Float, fill: Float) {
    card(SKETCH_EDGE, height - 2 * SKETCH_EDGE, x, wide)
    val left = x + 7f
    val room = wide - 14f
    val top = SKETCH_EDGE + lerp(8f, 10f, page)
    val names = lerp(0f, 12f, page)
    val floor = height - SKETCH_EDGE - 8f - names
    for (line in 0..4) rule(top + (floor - top) * line / 4, left, left + room, if (line % 2 == 0) 0.1f else 0.05f)
    // A corner per reading slides from the reading itself back to the one before: straight lines become steps.
    fun points(values: FloatArray): List<Offset> = buildList {
        values.forEachIndexed { index, value ->
            val at = left + room * index / (values.size - 1)
            val y = top + (floor - top) * (1f - value)
            if (index > 0) add(Offset(at - steps * room / (values.size - 1), y))
            add(Offset(at, y))
        }
    }
    val thickness = lerp(1.3f, 1.6f, page)
    line(points(CHART_DOWN), DOWN_INK, thickness, fill, floor)
    line(points(CHART_UP), UP_INK, thickness)
    faded(page) {
        val y = height - SKETCH_EDGE - 9f
        listOf(DOWN_INK, UP_INK).forEachIndexed { index, color ->
            box(left + index * 36f, y - 2.5f, 5f, 5f, 2.5f, color)
            word(left + 8f + index * 36f, y, 22f)
        }
    }
}

/** The throughput chart's two lines. */
private val DOWN_INK = Color(0xFFE5484D)
private val UP_INK = Color(0xFF2F8FE0)

// ───────────────────────────── Colours ─────────────────────────────

/** A made-up cell of [bands]' rows: its band and channel, named as on the pages. */
private class BandRow(val band: String, val channel: Long, val bandKey: String? = null, val channelKey: String? = null)

private fun lteRow(band: Int, channel: Long) = BandRow("B$band", channel, Highlights.lteBand(band), Highlights.earfcn(channel))
private fun nrRow(band: Int, channel: Long) = BandRow("n$band", channel, Highlights.nrBand(band), Highlights.nrArfcn(channel))

private val LTE_ROWS = listOf(lteRow(20, 6300), lteRow(3, 1300), lteRow(7, 2850), lteRow(1, 100), lteRow(28, 9260))
private val NR_ROWS = listOf(nrRow(78, 647_328), nrRow(28, 154_570), nrRow(1, 428_000), nrRow(3, 368_500), nrRow(77, 655_000))
private val WCDMA_ROWS = listOf(BandRow("B1", 10_713), BandRow("B8", 2_937), BandRow("B1", 10_688), BandRow("B8", 3_011), BandRow("B1", 10_663))
private val GSM_ROWS = listOf(BandRow("900", 62), BandRow("1800", 744), BandRow("900", 17), BandRow("900", 101), BandRow("1800", 690))
private val CDMA_ROWS = listOf(BandRow("BC0", 283), BandRow("BC1", 425), BandRow("BC0", 384), BandRow("BC0", 242), BandRow("BC1", 875))

/** Rows for [rat]'s legends: the person's own bands and carriers first where they are this technology's, then common ones. */
private fun bandRows(rat: Rat?, highlights: Highlights): List<BandRow> {
    val common = when (rat) {
        Rat.NR -> NR_ROWS
        Rat.WCDMA -> WCDMA_ROWS
        Rat.GSM -> GSM_ROWS
        Rat.CDMA, Rat.EVDO -> CDMA_ROWS
        Rat.LTE, null -> LTE_ROWS
    }
    if (rat != null && rat != Rat.LTE && rat != Rat.NR) return common
    val nr = rat == Rat.NR
    val own = highlights.carriers.filter { it.nr == nr }.take(2).map(::carrierRow) + highlights.bands.filter { it.nr == nr }.take(3).map(::bandRow)
    return (own + common).distinctBy { it.band to it.channel }.let { rows ->
        // A band named twice would hide what its colour does beside others.
        rows.filterIndexed { index, row -> index < own.size || own.none { it.band == row.band } }
    }.take(ROWS)
}

private const val ROWS = 5

private fun bandRow(item: Highlight): BandRow =
    (LTE_ROWS + NR_ROWS).firstOrNull { it.bandKey == item.key } ?: BandRow(item.key, 0, item.key)

/** A highlighted carrier with the band its channel lies in. */
private fun carrierRow(item: Highlight): BandRow {
    val cell = RadioCell(if (item.nr) Rat.NR else Rat.LTE, CellRole.NEIGHBOUR, arfcn = item.number.toInt())
    return BandRow(cell.bandName ?: "–", item.number, bandKey(cell), item.key)
}

/** [rat]'s legends (null: the rates') on bars from their best range to their worst, and the highlights on the bands beside them. */
@Composable
internal fun ColoursSketch(look: ModemCustom, rat: Rat?, modifier: Modifier = Modifier) {
    val inks = rememberHighlightInks(look.highlights, look.highlightPlaces).at(HighlightPlace.CELLS)
    val rows = rememberMorph(remember(rat, look.highlights) { bandRows(rat, look.highlights) })
    val keys = remember(rat) { LegendKey.entries.filter { it.rat == rat }.let { all -> SKETCHED.mapNotNull { level -> all.firstOrNull { it.level == level } }.ifEmpty { all } }.take(3) }
    val shown = rememberMorph(keys.map { it to look.legends.of(it) })
    Sketch(modifier) {
        val wide = grown
        // The columns' names come as the sketch grows.
        val head = 13f * wide
        val top = SKETCH_EDGE + head
        val tall = (height - top - SKETCH_EDGE) / ROWS
        val left = SKETCH_EDGE
        card(top, height - top - SKETCH_EDGE)
        val size = lerp(9f, 11f, wide)
        val band = left + lerp(17f, 24f, wide)
        val bars = left + lerp(35f, 112f, wide)
        for (index in 1 until ROWS) rule(top + index * tall, left, width - left)
        rows.each { list, part ->
            faded(part) {
                list.forEachIndexed { index, row ->
                    val middle = top + (index + 0.5f) * tall
                    // The first two as cells in use, the rest as neighbours.
                    val quiet = index > 1
                    val base = ink(if (quiet) 0.55f else 0.92f)
                    text(row.band, band, middle, size, inks.tint(base, row.bandKey, row.channelKey, quiet), 600)
                    if (row.channel > 0) faded(wide) { text(row.channel.toString(), left + 76f, middle, 10.5f, inks.tint(base, null, row.channelKey, quiet), 500) }
                }
            }
        }
        shown.each { legends, part ->
            faded(part) {
                // Two columns in a tile, the middle one opening as it grows.
                val weights = legends.indices.map { if (legends.size == 3 && it == 1) wide else 1f }
                val room = width - left - 7f - bars
                val gap = 5f
                val unit = (room - gap * (weights.sum() - 1f)) / weights.sum()
                var x = bars
                legends.forEachIndexed { column, (key, legend) ->
                    val span = unit * weights[column]
                    faded(weights[column]) {
                        faded(wide) { text(key.title, x + span / 2, SKETCH_EDGE + 5.5f, 8f, colors.mutedForeground, 500) }
                        for (index in 0 until ROWS) {
                            val middle = top + (index + 0.5f) * tall
                            val (value, color) = sample(key, legend, index)
                            val high = lerp(10f, 13f, wide)
                            bar(x, middle, span, high, legend.ratio(value, rootShaped = key.level == Level.BLER), color)
                            if (span > 18f) text(whole(value), x + span / 2, middle, lerp(7.5f, 9.5f, wide), ink(0.95f), 600)
                        }
                    }
                    x += span + gap * weights[column]
                }
            }
        }
    }
}

/** The levels a sketch shows of a technology's legends, first those the cell tables have. */
private val SKETCHED = listOf(Level.RSRP, Level.RSCP, Level.RXLEV, Level.RSRQ, Level.ECN0, Level.C2I, Level.SINR, Level.RSSI, Level.RXQUAL, Level.BLER, Level.DOWN, Level.UP)

/** A value in the middle of the [row]th of [ROWS] ranges, from the best down, and the range's colour. */
private fun sample(key: LegendKey, legend: Legend, row: Int): Pair<Double, Color> {
    val last = legend.colors.lastIndex
    val down = Math.round(row * last / (ROWS - 1f))
    val range = if (key.level.betterUp) down else last - down
    return (legend.bounds[range] + legend.bounds[range + 1]) / 2 to legend.colors[range]
}

// ───────────────────────────── Signaling and events ─────────────────────────────

private class SampleMessage(val layer: String, val ink: (Pen) -> Color, val up: Boolean, val name: String, val hints: List<String>, val time: String)

/** The newest first. */
private val MESSAGES = listOf(
    SampleMessage("RRC", { it.colors.brandBlue }, false, "RRC Reconfiguration", listOf("n78 100 MHz", "4×4"), "12:04:33"),
    SampleMessage("EMM", { it.colors.primary }, true, "TAU Request", listOf("TAC 49401"), "12:04:31"),
    SampleMessage("RRC", { it.colors.brandBlue }, true, "Measurement Report", listOf("A3 n78 −82"), "12:04:28"),
    SampleMessage("ESM", { it.colors.emerald }, false, "Activate Bearer", listOf("ims", "QCI 5"), "12:04:26"),
    SampleMessage("SIP", { it.colors.amber }, true, "INVITE", listOf("VoLTE"), "12:04:21"),
    SampleMessage("EMM", { it.colors.primary }, false, "TAU Accept", listOf("T3412 54 min"), "12:04:19"),
    SampleMessage("RRC", { it.colors.brandBlue }, false, "RRC Release", listOf("Idle"), "12:04:12"),
)

/** The list, and on a page an opened message beside it. */
@Composable
internal fun SignallingSketch(look: ModemCustom, modifier: Modifier = Modifier) {
    val bottom = rememberGlide(look.listOrder == ListOrder.NEWEST_AT_BOTTOM)
    val hints = rememberGlide(look.signallingHints)
    val headers = rememberGlide(look.signallingHeaders)
    val fields = rememberGlide(look.messagePane == MessagePane.FIELDS)
    Sketch(modifier) {
        val wide = grown
        val list = lerp(width - 2 * SKETCH_EDGE, width * 0.57f, wide)
        messages(list, wide, bottom.value, hints.value)
        faded(wide) { message(SKETCH_EDGE + list + 8f, headers.value, fields.value) }
    }
}

private fun Pen.messages(wide: Float, page: Float, bottom: Float, hints: Float) {
    val tall = lerp(lerp(17.5f, 22f, page), lerp(24f, 29.5f, page), hints)
    val left = SKETCH_EDGE
    val size = lerp(8f, 9.5f, page)
    val small = lerp(6.5f, 7.5f, page)
    within(left, 0f, wide, height) {
        MESSAGES.forEachIndexed { index, message ->
            // Newest on top it is the first row from the top edge, else the last at the bottom one.
            val y = lerp(SKETCH_EDGE - 1f + index * tall, height - SKETCH_EDGE + 1f - (index + 1) * tall, bottom)
            if (y > height || y + tall < 0f) return@forEachIndexed
            // Rows cut by the edge the list goes on past are paler.
            val cut = minOf(between(y + tall, 0f, tall), between(height - y, 0f, tall))
            faded(0.25f + 0.75f * cut) {
                val middle = y + tall / 2
                val tag = lerp(18f, 23f, page)
                box(left + 1f, middle - lerp(5f, 6.5f, page), tag, lerp(10f, 13f, page), 3f, message.ink(this).copy(alpha = if (colors.isDark) 0.32f else 0.2f))
                text(message.layer, left + 1f + tag / 2, middle, lerp(6.5f, 7.5f, page), ink(0.95f), 700)
                val arrow = left + tag + lerp(7f, 9f, page)
                text(if (message.up) "↑" else "↓", arrow, middle, lerp(8.5f, 10f, page), if (message.up) colors.amber else colors.brandBlue, 700)
                val start = arrow + lerp(6f, 8f, page)
                val line = lerp(middle, y + lerp(7f, 8.5f, page), hints)
                val time = if (page < 0.5f) message.time.drop(3) else message.time
                val room = left + wide - 2f - widthOf(time, small, 400, mono = true) - 3f - start
                text(fitted(message.name, room, size), start, line, size, ink(if (index == 0) 0.95f else 0.7f), 600, Hang.START)
                text(time, left + wide - 2f, line, small, if (index == 0) colors.primary else colors.mutedForeground, 400, Hang.END, mono = true)
                faded(hints) {
                    var x = start
                    val chip = line + lerp(10f, 12f, page)
                    for (hint in message.hints) {
                        val span = widthOf(hint, small) + 7f
                        if (x + span > left + wide) break
                        box(x, chip - lerp(4.5f, 5.5f, page), span, lerp(9f, 11f, page), 3f, ink(0.09f))
                        text(hint, x + span / 2, chip, small, ink(0.7f))
                        x += span + 3f
                    }
                }
                rule(y + tall, left, left + wide)
            }
        }
    }
}

/** [text] cut with an ellipsis to [room]. */
private fun Pen.fitted(text: String, room: Float, size: Float): String {
    if (widthOf(text, size, 600) <= room) return text
    var end = text.length - 1
    while (end > 1 && widthOf(text.take(end).trimEnd() + "…", size, 600) > room) end--
    return text.take(end).trimEnd() + "…"
}

private fun Pen.message(x: Float, headers: Float, fields: Float) {
    val wide = width - SKETCH_EDGE - x
    val top = SKETCH_EDGE
    card(top, height - 2 * top, x, wide)
    // The two tabs, the picked one raised.
    val inner = wide - 12f
    box(x + 6f, top + 6f, inner, 15f, 5f, ink(0.07f))
    box(x + 7f + fields * (inner / 2 - 1f), top + 7f, inner / 2 - 1f, 13f, 4f, ink(0.13f))
    listOf("Overview" to 1f - fields, "Fields" to fields).forEachIndexed { index, (name, on) ->
        text(name, x + 6f + inner * (0.25f + 0.5f * index), top + 13.5f, 7.5f, ink(lerp(0.45f, 0.95f, on)), 600)
    }
    var y = top + 29f
    faded(headers) {
        box(x + 6f, y - 3f, inner, 20f, 4f, ink(0.05f))
        word(x + 10f, y + 3f, wide * 0.55f, ink(0.32f), 3f)
        word(x + 10f, y + 10.5f, wide * 0.4f, ink(0.32f), 3f)
    }
    y += 24f * headers
    val end = height - top - 5f
    faded(1f - fields) {
        var line = y + 3f
        for ((name, value) in OVERVIEW) {
            if (line > end) break
            word(x + 10f, line, (wide - 20f) * name)
            word(x + wide - 10f - (wide - 20f) * value, line, (wide - 20f) * value, ink(0.55f))
            line += 13.5f
        }
    }
    faded(fields) {
        var line = y + 2f
        for ((indent, name) in TREE) {
            if (line > end) break
            word(x + 10f + indent, line, wide * name, ink(0.3f), 3f)
            word(x + 14f + indent + wide * name, line, wide * (0.62f - name) * 0.7f, colors.primary.copy(alpha = 0.7f), 3f)
            line += 8.5f
        }
    }
}

/** An overview's lines: the widths of a name and its value, shares of the line. */
private val OVERVIEW = listOf(0.4f to 0.35f, 0.3f to 0.42f, 0.46f to 0.25f, 0.34f to 0.3f, 0.4f to 0.38f, 0.28f to 0.32f, 0.44f to 0.3f, 0.36f to 0.4f)

/** Decoded fields: each line's indent, dp, and its name's width. */
private val TREE = listOf(0f to 0.3f, 7f to 0.24f, 14f to 0.3f, 14f to 0.2f, 21f to 0.24f, 14f to 0.27f, 7f to 0.3f, 14f to 0.18f, 14f to 0.26f, 7f to 0.22f, 14f to 0.3f, 21f to 0.2f)
