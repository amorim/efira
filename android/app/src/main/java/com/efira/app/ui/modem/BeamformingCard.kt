package com.efira.app.ui.modem

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.efira.app.modem.NrPanel
import com.efira.app.modem.NrPrecoder
import com.efira.app.modem.Rat
import com.efira.app.ui.settings.Card
import com.efira.app.ui.theme.appColors
import kotlin.math.abs

/** Most beams a line has. */
private const val BEAM_COLUMNS = 4

private const val MOVE_MS = 220

/** The beam asked for on the grid: as strong as a bar's fill, over a trail of at most half that. */
private const val MARK_ALPHA = 0.8f

/**
 * How the cell aims at the phone, coarse to fine: the SSB beams, the CSI-RS beams the phone chose, and the precoder it asks
 * for on the panel's grid of beams. The beam in use has its title in the values' ink.
 */
@Composable
internal fun BeamformingCard(list: List<CarrierBeams>) {
    PageHeading("Beamforming", under = true)
    Card {
        list.forEachIndexed { place, beams ->
            if (place > 0) PartLine()
            val ink = carrierInk(beams.carrier, carrierInk(beams.index))
            SsbLines(beams, ink)
            CsiRsLines(beams)
            val report = beams.report
            MatrixLine("Ports / Panel", 1) { Plain(report?.let { "${it.ports} / ${it.panel?.let { p -> "${p.n1} x ${p.n2}" } ?: "–"}" }, ink) }
            beams.panel?.let { panel -> MatrixLine("PMI", 1) { BeamGrid(panel, beams.precoder, beams.trail) } }
            if (place == 0) {
                val asked = beams.precoder
                MatrixTitles(listOf("PMI i1", "PMI i2", "SRS Switching"), named = false)
                MatrixLine(null, 3) { column ->
                    when (column) {
                        0 -> Plain(asked?.let { "${it.i11} / ${it.i12} / ${it.i13}" })
                        1 -> Plain(asked?.i2?.toString())
                        else -> Plain(beams.carrier.beamSetup?.srs)
                    }
                }
            }
        }
    }
}

/** The carrier's SSB beams, up to four a line, named once; the last line's free columns stay empty, so bars keep one width. */
@Composable
private fun SsbLines(beams: CarrierBeams, ink: Color?) {
    val all = beams.beams
    val columns = minOf(BEAM_COLUMNS, maxOf(all.size, 1))
    if (all.isEmpty()) MatrixTitles(listOf(""), label = beams.title, labelColor = ink)
    all.chunked(columns).forEachIndexed { line, part ->
        MatrixTitles(
            part.map { "SSB $it" } + List(columns - part.size) { "" }, label = beams.title.takeIf { line == 0 }, labelColor = ink, marked = part.indexOf(beams.carrier.ssb),
        )
        MatrixLine(if (line == 0) "SS RSRP" else "", columns) { column ->
            part.getOrNull(column)?.let { index ->
                val rsrp = beams.heard[index]
                LevelBar(Level.RSRP, rsrp, rsrp?.let { "${level(it)} dBm" }, rat = Rat.NR)
            }
        }
    }
}

/** How often each CSI-RS beam was chosen (CRI, its place in the set); nothing where the cell has only one. */
@Composable
private fun CsiRsLines(beams: CarrierBeams) {
    val count = beams.report?.beams?.takeIf { it > 1 } ?: return
    val columns = minOf(BEAM_COLUMNS, count)
    (0 until count.coerceAtMost(MOST_BEAMS)).chunked(columns).forEachIndexed { line, part ->
        MatrixTitles(part.map { "CRI $it" } + List(columns - part.size) { "" }, marked = part.indexOf(beams.pmi?.cri))
        MatrixLine(if (line == 0) "CSI-RS" else "", columns) { column -> part.getOrNull(column)?.let { Share(beams.resources?.get(it)?.let(Math::round)?.toDouble()) } }
    }
}

/** The trail as drawn, on its way from the last one to the new one. */
@Stable
private class TrailFade {
    private var from: Map<Int, Float> = emptyMap()
    private var to: Map<Int, Float> = emptyMap()
    private val progress = Animatable(1f)

    fun at(place: Int): Float = progress.value.let { p -> (from[place] ?: 0f) * (1f - p) + (to[place] ?: 0f) * p }

    suspend fun move(next: Map<Int, Float>) {
        if (next == to) return
        val places = from.keys + to.keys
        from = places.associateWith(::at)
        to = next
        progress.snapTo(0f)
        progress.animateTo(1f, tween(MOVE_MS, easing = FastOutSlowInEasing))
    }
}

/** A grid row's height, and a single row's: a bar's. */
private val GRID_ROW = 11.dp

/**
 * The panel's beams, index 0 in the middle: there all antennas are in phase, the beam straight ahead, and the indices go
 * round, so the last one is next to the first. Filled: the beam asked for, over its trail; outlined: the one some of the
 * layers use beside it. The numbering's left and right are the antenna's own, so none is written.
 */
@Composable
private fun BeamGrid(panel: NrPanel, asked: NrPrecoder?, trail: Map<Int, Float>) {
    val colors = appColors
    val track = colors.foreground.copy(alpha = if (colors.isDark) 0.06f else 0.08f)
    val fade = remember(panel) { TrailFade() }
    LaunchedEffect(fade, trail) { fade.move(trail) }
    val first = rememberSpot(panel, asked?.let { it.column.toFloat() to it.row.toFloat() })
    val second = rememberSpot(panel, asked?.second?.let { (column, row) -> column.toFloat() to row.toFloat() })
    val width = asked?.width ?: 1
    Canvas(Modifier.fillMaxWidth().height(if (panel.rows == 1) LEVEL_BAR_HEIGHT else GRID_ROW * panel.rows.coerceAtMost(12))) {
        val wide = size.width / panel.columns
        val high = size.height / panel.rows
        val gap = (if (wide > 12.dp.toPx()) 2.dp else 1.5.dp).toPx()
        val corner = CornerRadius(minOf(4.dp.toPx(), wide / 4, high / 4))
        fun place(column: Float, row: Float) = Offset(column * wide + gap / 2, (panel.rows - 1 - row) * high + gap / 2)
        val area = Size(wide - gap, high - gap)
        for (row in 0 until panel.rows) for (column in 0 until panel.columns) {
            val at = place(middled(column.toFloat(), panel.columns), middled(row.toFloat(), panel.rows))
            drawRoundRect(track, at, area, corner)
            val share = fade.at(row * panel.columns + column)
            if (share > 0f) drawRoundRect(AmountBlue, at, area, corner, alpha = 0.12f * minOf(1f, share * 8) + 0.28f * share)
        }
        val line = 1.5.dp.toPx()
        val apart = second.alpha()
        if (apart > 0f) {
            val at = second.place()
            drawRoundRect(AmountBlue, place(at.x, at.y) + Offset(line / 2, line / 2), Size(area.width - line, area.height - line), corner, style = Stroke(line), alpha = MARK_ALPHA * apart)
        }
        val shown = first.alpha()
        if (shown > 0f) {
            val at = first.place()
            drawRoundRect(AmountBlue, place(at.x, at.y), Size(wide * width - gap, area.height), corner, alpha = MARK_ALPHA * shown)
        }
    }
}

/** An index's place with 0 in the middle; a single row's only one stays. */
private fun middled(index: Float, count: Int): Float = if (count == 1) index else (index + count / 2) % count

private class Spot(val place: () -> Offset, val alpha: () -> Float)

/** A mark's place in cells, gliding to a new beam; over the grid's edge, where the indices wrap, it changes sides at once. */
@Composable
private fun rememberSpot(panel: NrPanel, at: Pair<Float, Float>?): Spot {
    // Kept without being state: read and written only as the target changes.
    val last = remember(panel) { arrayOfNulls<Offset>(1) }
    val target = at?.let { (column, row) -> Offset(middled(column, panel.columns), middled(row, panel.rows)) }
    val before = last[0]
    val far = target != null && (before == null || abs(target.x - before.x) > panel.columns / 2f || abs(target.y - before.y) > panel.rows / 2f)
    if (target != null) last[0] = target
    val place = animateOffsetAsState(target ?: before ?: Offset.Zero, if (far) snap() else tween(MOVE_MS, easing = FastOutSlowInEasing), label = "beam")
    val alpha = animateFloatAsState(if (target == null) 0f else 1f, tween(MOVE_MS), label = "beam shown")
    return remember(place, alpha) { Spot({ place.value }, { alpha.value }) }
}
