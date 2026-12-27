package com.efira.app.ui.modem

import androidx.compose.animation.Animatable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.efira.app.core.CellFileParser
import com.efira.app.core.CellTech
import com.efira.app.core.FileCell
import com.efira.app.core.Highlight
import com.efira.app.core.HighlightPlace
import com.efira.app.core.Highlights
import com.efira.app.modem.Rat
import com.efira.app.modem.RadioCell
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Colours of the highlighted bands and carriers as drawn, and which places show them: each eases in, out and to a new
 * colour over [HIGHLIGHT_MS], so the values that use them need no animation of their own.
 */
@Stable
internal class HighlightState(initial: Map<String, Color>, shown: Set<HighlightPlace>) {
    internal class Mark(color: Color, shown: Float) {
        val color = Animatable(color)
        val shown = Animatable(shown)
    }

    internal val marks = mutableStateMapOf<String, Mark>().apply { for ((key, color) in initial) put(key, Mark(color, 1f)) }

    /** How much each place shows its highlights, 0 to 1. */
    internal val places = HighlightPlace.entries.associateWith { Animatable(if (it in shown) 1f else 0f) }

    private val views = HighlightPlace.entries.associateWith { HighlightInks(this, it) }

    fun at(place: HighlightPlace): HighlightInks = views.getValue(place)
}

/** The highlights as one place ([place]) shows them; a null [place] shows them everywhere. */
@Stable
internal class HighlightInks(private val state: HighlightState? = null, private val place: HighlightPlace? = null) {
    /** The same highlights as [place] shows them. */
    fun at(place: HighlightPlace): HighlightInks = state?.at(place) ?: this

    private val showing: Float get() = place?.let { state?.places?.getValue(it)?.value } ?: 1f

    /**
     * [base] with the highlight of [band], then of [channel] (a carrier's colour wins over its band's) laid over it.
     * [quiet]: a neighbour's value, its highlight at [QUIET_HIGHLIGHT] as its text is quieter too.
     */
    fun tint(base: Color, band: String?, channel: String? = null, quiet: Boolean = false): Color {
        val marks = state?.marks ?: return base
        if (marks.isEmpty()) return base
        val showing = showing
        if (showing <= 0f) return base
        var ink = base
        for (key in arrayOf(band, channel)) {
            val mark = key?.let(marks::get) ?: continue
            val color = mark.color.value
            ink = lerp(ink, if (quiet) color.copy(alpha = color.alpha * QUIET_HIGHLIGHT) else color, mark.shown.value * showing)
        }
        return ink
    }

    /** True if [band] or [channel] is highlighted here (or still fading out). */
    fun marks(band: String?, channel: String? = null): Boolean {
        val marks = state?.marks ?: return false
        return showing > 0f && ((band != null && band in marks) || (channel != null && channel in marks))
    }
}

internal val LocalHighlights = staticCompositionLocalOf { HighlightInks() }

/** Highlight fade and colour change, ms. */
private const val HIGHLIGHT_MS = 220

/** A neighbour's highlight opacity: quieter than a cell in use, as its text is. */
internal const val QUIET_HIGHLIGHT = 0.8f

/** [highlights] as drawn on this theme in the [places] chosen; the first ones show at once, later changes ease. */
@Composable
internal fun rememberHighlightInks(highlights: Highlights, places: Set<HighlightPlace>): HighlightInks {
    val dark = appColors.isDark
    val state = remember { HighlightState(highlights.all.associate { it.key to highlightInk(it, dark) }, places) }
    LaunchedEffect(highlights, dark) {
        val wanted = highlights.all.associate { it.key to highlightInk(it, dark) }
        coroutineScope {
            for ((key, color) in wanted) {
                val mark = state.marks[key]
                if (mark == null) {
                    val fresh = HighlightState.Mark(color, 0f)
                    state.marks[key] = fresh
                    launch { fresh.shown.animateTo(1f, tween(HIGHLIGHT_MS)) }
                } else {
                    launch { mark.color.animateTo(color, tween(HIGHLIGHT_MS)) }
                    launch { mark.shown.animateTo(1f, tween(HIGHLIGHT_MS)) }
                }
            }
            for ((key, mark) in state.marks.toList()) {
                if (key in wanted) continue
                launch {
                    mark.shown.animateTo(0f, tween(HIGHLIGHT_MS))
                    state.marks.remove(key)
                }
            }
        }
    }
    LaunchedEffect(places) {
        for ((place, shown) in state.places) launch { shown.animateTo(if (place in places) 1f else 0f, tween(HIGHLIGHT_MS)) }
    }
    return remember(state) { HighlightInks(state) }
}

/** [base] (null: the page's value ink) with the highlight of [band] or [channel]; [base] itself if neither is marked. */
@Composable
internal fun HighlightInks.marked(base: Color?, band: String?, channel: String? = null, quiet: Boolean = false): Color? =
    if (!marks(band, channel)) base else tint(base ?: ModemInk.value, band, channel, quiet)

/** A highlight's colour on this theme: its own, else its hue in the SCell palette's default row. */
internal fun highlightInk(item: Highlight, dark: Boolean): Color =
    opaque(item.own ?: (if (dark) PALETTE_DARK[DEFAULT_SHADE_DARK] else PALETTE_LIGHT[DEFAULT_SHADE_LIGHT])[item.hue.coerceIn(0, Highlights.COLUMNS - 1)])

private val PALETTE_DARK by lazy { sccInks(true) }
private val PALETTE_LIGHT by lazy { sccInks(false) }

/** The palette rows a highlight takes by default: vivid on dark (the second row is pastel there), deep enough on light. */
private const val DEFAULT_SHADE_DARK = 2
private const val DEFAULT_SHADE_LIGHT = 1

/**
 * A cell's band key ("B20", "n78"): its band name, the band or the one its channel lies in. LTE and NR only, as other
 * RATs' band numbers would collide with LTE's.
 */
internal fun bandKey(cell: RadioCell): String? = if (cell.rat == Rat.LTE || cell.rat == Rat.NR) cell.bandName else null

/** A cell's channel key ("L1300", "N636666"); LTE and NR only. */
internal fun channelKey(cell: RadioCell): String? = when (cell.rat) {
    Rat.LTE -> Highlights.earfcn(cell.arfcn?.toLong())
    Rat.NR -> Highlights.nrArfcn(cell.arfcn?.toLong())
    else -> null
}

/** Band keys of a cell file's cell: the bands the file names, or else those its channel lies in. */
internal fun bandKeys(cell: FileCell): List<String> {
    val nr = cell.tech == CellTech.NR
    if (!nr && cell.tech != CellTech.LTE) return emptyList()
    return Highlights.namedBands(cell.band, nr).ifEmpty { Highlights.namedBands(CellFileParser.bandOf(cell.tech, cell.channel), nr) }
}

internal fun channelKey(cell: FileCell): String? {
    val channel = cell.channel.takeIf { it >= 0 }?.toLong()
    return when (cell.tech) {
        CellTech.LTE -> Highlights.earfcn(channel)
        CellTech.NR -> Highlights.nrArfcn(channel)
        else -> null
    }
}
