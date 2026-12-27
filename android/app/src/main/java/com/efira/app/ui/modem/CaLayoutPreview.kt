package com.efira.app.ui.modem

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.util.lerp
import com.efira.app.R
import com.efira.app.core.CA_COLUMNS
import com.efira.app.core.CaLayout

/** Schematic of the CA matrix as [look] lays its carriers out: placement only, no readings. */
@Composable
internal fun CaSketch(look: ModemCustom, modifier: Modifier = Modifier) {
    val inks = rememberSccGlide(look.sccInk)
    // The line's length is part of the choice only where it shows, so it doesn't fade a layout that ignores it.
    val shape = rememberMorph(look.caLayout to if (look.caLayout == CaLayout.ONE_BLOCK) look.caColumns else 0)
    val counts = (CA_COLUMNS.first..CA_COLUMNS.last + 1).associateWith { pluralStringResource(R.plurals.modem_carriers, it, it) }
    Sketch(modifier, fade = true) {
        val carriers = listOf(ink(0.6f)) + (1..6).map { inks[it].copy(alpha = 0.9f) }
        val wide = grown
        shape.each { (layout, columns), part ->
            faded(part) {
                when (layout) {
                    CaLayout.ONE_BLOCK -> oneBlock(carriers, columns, wide, counts)
                    CaLayout.TWO_COLUMNS -> twoColumns(carriers, wide)
                    CaLayout.TABLES -> tables(carriers, wide)
                    CaLayout.CARDS -> cards(carriers, wide)
                }
            }
        }
    }
}

/** A matrix line's content: text, or a bar for a level (legend colours) or an amount. */
private enum class Kind(val color: Color?, val fills: FloatArray) {
    TEXT(null, FloatArray(7)),
    RSRP(Color(0xFFC3C23A), floatArrayOf(0.62f, 0.48f, 0.55f, 0.4f, 0.58f, 0.36f, 0.5f)),
    SINR(Color(0xFFE07B2A), floatArrayOf(0.46f, 0.3f, 0.52f, 0.38f, 0.26f, 0.42f, 0.34f)),
    BLER(Color(0xFF22B04B), floatArrayOf(0.2f, 0.28f, 0.12f, 0.35f, 0.18f, 0.3f, 0.15f)),
    AMOUNT(AmountBlue, floatArrayOf(0.8f, 0.7f, 0.4f, 0.6f, 0.36f, 0.55f, 0.42f)),
    CQI(CqiAmber, floatArrayOf(0.45f, 0.38f, 0.4f, 0.3f, 0.35f, 0.28f, 0.33f)),
}

/** A carrier's value across [width]: a centred word, or a bar filled to its level. */
private fun Pen.value(x: Float, middle: Float, width: Float, height: Float, kind: Kind, slot: Int, carriers: List<Color>) {
    if (kind.color == null) word(x + width * 0.2f, middle, width * 0.6f, carriers[slot]) else bar(x, middle, width, height, kind.fills[slot], kind.color)
}

/**
 * Matrix lines over [groups] (columns of one or two carriers), names at the left, flush to the columns, [side] in from the
 * ends of the [across] dp after [from]. Returns the bottom y.
 */
private fun Pen.matrix(
    top: Float, groups: List<List<Int>>, kinds: List<Kind>, carriers: List<Color>, wide: Float,
    from: Float = 0f, across: Float = width, side: Float = lerp(10f, 16f, wide),
): Float {
    val columns = groups.size
    val gap = lerp(2.5f, 4f, wide)
    val item = lerp(5f, 7f, wide)
    val pairGap = lerp(1.5f, 2f, wide)
    val rowHeight = if (groups.any { it.size > 1 }) item * 2 + pairGap else item
    val rowGap = if (columns > 2) lerp(3.5f, 5f, wide) else lerp(2.5f, 3.5f, wide)
    val names = across * (if (columns > 2) 0.2f else 0.27f)
    val column = (across - 2 * side - names - gap * columns) / columns
    fun left(index: Int) = from + side + names + gap + index * (column + gap)
    var y = top + SKETCH_WORD / 2
    for (index in groups.indices) word(left(index) + column * 0.25f, y, column * 0.5f)
    y += lerp(5.5f, 7f, wide)
    for (kind in kinds) {
        val middle = y + rowHeight / 2
        word(from + side + names * 0.28f, middle, names * 0.72f)
        groups.forEachIndexed { index, group ->
            if (group.size == 1) value(left(index), middle, column, item, kind, group[0], carriers)
            else group.forEachIndexed { k, slot -> value(left(index), y + item / 2 + k * (item + pairGap), column, item, kind, slot, carriers) }
        }
        y += rowHeight + rowGap
    }
    return y - rowGap
}

/**
 * The default layout: a column per carrier for [line] of them. Over a page a matrix with one carrier more comes in beside
 * it, two a column, each under its count.
 */
private fun Pen.oneBlock(carriers: List<Color>, line: Int, wide: Float, counts: Map<Int, String>) {
    val kinds = listOf(Kind.TEXT, Kind.TEXT, Kind.RSRP, Kind.SINR, Kind.BLER, Kind.AMOUNT, Kind.CQI)
    val whole = width - 2 * SKETCH_EDGE
    val half = (whole - SKETCH_GAP) / 2
    fun block(count: Int, x: Float, across: Float) {
        faded(wide) { text(counts.getValue(count), x + 8f, SKETCH_EDGE + 11f, 9f, colors.emerald, 600, Hang.START) }
        val plan = carrierPlan(count, line)
        val groups = if (plan.pairs) paired(List(count) { it }) else List(count) { listOf(it) }
        val bottom = matrix(SKETCH_EDGE + lerp(6f, 22f, wide), groups, kinds, carriers, wide, x, across, side = lerp(4f, 8f, wide)) + 6f
        card(SKETCH_EDGE, bottom - SKETCH_EDGE, x, across)
    }
    block(line, SKETCH_EDGE, lerp(whole, half, wide))
    faded(wide) { block(line + 1, lerp(width, SKETCH_EDGE + half + SKETCH_GAP, wide), half) }
}

/** Two columns per block, blocks stacked. */
private fun Pen.twoColumns(carriers: List<Color>, wide: Float) {
    val kinds = listOf(Kind.TEXT, Kind.RSRP, Kind.AMOUNT)
    var top = SKETCH_EDGE
    for (block in listOf(listOf(listOf(0), listOf(1, 2)), listOf(listOf(3, 4), listOf(5, 6)))) {
        val bottom = matrix(top + 6f, block, kinds, carriers, wide) + 6f
        card(top, bottom - top)
        top = bottom + SKETCH_EDGE
    }
}

/** One table per value kind, one carrier per row; the second table runs off the bottom. */
private fun Pen.tables(carriers: List<Color>, wide: Float) {
    val side = lerp(6f, 10f, wide)
    val inner = lerp(5f, 8f, wide)
    val row = lerp(8.5f, 12f, wide)
    val gap = lerp(2.5f, 4f, wide)
    val name = lerp(6f, 9f, wide)
    val weights = floatArrayOf(0.6f, 0.55f, 1f, 0.7f, 1.1f, 1f)
    val kinds = listOf(Kind.TEXT, Kind.TEXT, Kind.TEXT, Kind.TEXT, Kind.RSRP, Kind.SINR)
    val schedulingKinds = listOf(Kind.TEXT, Kind.TEXT, Kind.TEXT, Kind.TEXT, Kind.AMOUNT, Kind.AMOUNT)
    val room = width - 2 * side - 2 * inner - name - gap * weights.size
    val total = weights.sum()
    var y = SKETCH_EDGE
    for (table in listOf(kinds, schedulingKinds)) {
        word(side + 2f, y + SKETCH_WORD / 2, lerp(22f, 34f, wide))
        y += 8f
        var x = side + inner + name + gap
        for (weight in weights) {
            val w = room * weight / total
            word(x + w * 0.2f, y + SKETCH_WORD / 2, w * 0.6f)
            x += w + gap
        }
        y += 7f
        card(y, row * 7 + 4f, side, width - 2 * side)
        y += 2f
        for (slot in 0..6) {
            if (slot > 0) rule(y, side + inner, width - side - inner)
            word(side + inner, y + row / 2, name * 0.8f, carriers[slot])
            x = side + inner + name + gap
            table.forEachIndexed { index, kind ->
                val w = room * weights[index] / total
                value(x, y + row / 2, w, row - lerp(3.5f, 5f, wide), kind, slot, carriers)
                x += w + gap
            }
            y += row
        }
        y += 8f
    }
}

/** One card per carrier: name and rate, a row of level bars, a row of scheduling bars, a text row. */
private fun Pen.cards(carriers: List<Color>, wide: Float) {
    val side = lerp(6f, 10f, wide)
    val inner = lerp(6f, 8f, wide)
    val gap = lerp(3f, 4f, wide)
    val bar = lerp(5f, 7f, wide)
    val tall = lerp(35f, 48f, wide)
    var y = SKETCH_EDGE
    for (slot in 0..3) {
        if (y > height) break
        card(y, tall, side, width - 2 * side)
        val left = side + inner
        val right = width - side - inner
        val first = y + tall * 0.18f
        word(left, first, lerp(12f, 20f, wide), carriers[slot])
        word(left + lerp(18f, 30f, wide), first, (right - left) * 0.42f, carriers[slot])
        val rate = lerp(20f, 34f, wide)
        word(right - rate, first, rate, carriers[slot])
        val third = (right - left - 2 * gap) / 3
        listOf(Kind.RSRP, Kind.SINR, Kind.BLER).forEachIndexed { index, kind -> value(left + index * (third + gap), y + tall * 0.41f, third, bar, kind, slot, carriers) }
        listOf(Kind.AMOUNT, Kind.AMOUNT, Kind.CQI).forEachIndexed { index, kind -> value(left + index * (third + gap), y + tall * 0.64f, third, bar, kind, slot, carriers) }
        word(left, y + tall * 0.84f, (right - left) * 0.5f)
        y += tall + SKETCH_EDGE
    }
}
