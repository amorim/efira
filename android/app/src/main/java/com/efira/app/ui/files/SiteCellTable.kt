package com.efira.app.ui.files

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.CellDetails
import com.efira.app.core.CellKey
import com.efira.app.core.CellTech
import com.efira.app.core.FileCell
import com.efira.app.core.FileSite
import com.efira.app.core.HighlightPlace
import com.efira.app.modem.CollectedOnSite
import com.efira.app.ui.modem.LocalHighlights
import com.efira.app.ui.modem.bandKeys
import com.efira.app.ui.modem.channelKey
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.time.LocalDate

/** A cell of a site's card: the file's, or the [collected] one in its place or beside it, with what else the phone knows of it. */
internal class CardCell(val cell: FileCell, val collected: CollectedOnSite?, details: CellDetails? = null) {
    /** What the modem said lately comes before what the file has; an azimuth is only estimated where the file has none. */
    val widthKhz: Int = details?.widthKhz?.takeIf { it >= 0 } ?: cell.widthKhz
    val ports: Int = details?.portCount?.takeIf { it >= 0 } ?: cell.ports
    val azimuth: String? = if (cell.azimuth >= 0) FileCell.directionText(cell.azimuth) else details?.azimuth?.takeIf { it >= 0 }?.let { "~$it°" }
    val bandKeys: List<String> = bandKeys(cell)
    val channelKey: String? = channelKey(cell)

    companion object {
        fun of(cell: FileCell, collected: CollectedOnSite?, details: Map<CellKey, CellDetails>): CardCell {
            val key = collected?.cell?.key ?: CellKey(cell.mcc * 1000 + cell.mnc, cell.tech, cell.id)
            return CardCell(cell, collected, details[key])
        }
    }
}

/** The cells of one technology and one eNB, gNB or RNC, which stand under one heading; [name] tells it from the others. */
internal class CellGroup(val tech: CellTech, val site: FileSite, val name: String, val cells: List<CardCell>) {
    /** The day all of them were collected, as new ones: the heading has it then, not each row. */
    val collected: LocalDate? = cells.map { each -> each.collected?.takeIf { changes(it).isEmpty() }?.cell?.last }.distinct().singleOrNull()

    /** The areas (LAC, TAC) its cells are in: one as a rule, but a node may have its cells in several. */
    val areas: List<Int> = cells.map { it.cell.area }.filter { it >= 0 }.distinct()

    companion object {
        fun of(mast: List<FileSite>, cellsOf: Map<FileSite, List<CardCell>>): List<CellGroup> = CellTech.entries.flatMap { tech ->
            mast.flatMap { site ->
                cellsOf.getValue(site).filter { it.cell.tech == tech }.groupBy { if (tech == CellTech.GSM) -1 else it.cell.node }
                    .map { (node, cells) -> CellGroup(tech, site, nameOf(tech, node, site, several = mast.size > 1), cells) }
            }
        }

        /** The site's name where the mast has [several], and the node's number unless the site's name has it. */
        private fun nameOf(tech: CellTech, node: Long, site: FileSite, several: Boolean): String {
            val number = if (node >= 0) "${nodeTitle(tech)} $node" else null
            val told = if (several) node.toString() in site.name.split(NOT_DIGITS) else site.name == number
            return listOfNotNull(site.name.takeIf { several }, number.takeIf { !told }).joinToString(" · ")
        }

        private val NOT_DIGITS = Regex("\\D+")
    }
}

/** A column: what a cell has in it, null for nothing. */
internal enum class CellColumn(val of: (CardCell) -> String?) {
    CELL({ on -> on.cell.cell.takeIf { it >= 0 }?.toString() }),
    BAND({ it.cell.band }),
    CHANNEL({ it.cell.channel.shown() }),
    WIDTH({ on -> on.widthKhz.takeIf { it >= 0 }?.let(CellDetails::megahertz) }),
    CODE({ it.cell.code.shown() }),
    AZIMUTH({ it.azimuth }),
    PORTS({ it.ports.shown() }),
    AREA({ it.cell.area.shown() }),
    ;

    @Composable
    fun title(tech: CellTech): String = when (this) {
        CELL -> stringResource(R.string.file_site_cell)
        BAND -> stringResource(R.string.file_field_band)
        CHANNEL -> stringResource(R.string.file_site_channel)
        WIDTH -> stringResource(R.string.file_site_width)
        CODE -> codeTitle(tech)
        AZIMUTH -> stringResource(R.string.file_site_azimuth)
        PORTS -> stringResource(if (tech == CellTech.NR) R.string.file_site_csi_ports else R.string.file_site_tx_ports)
        AREA -> areaTitle(tech)
    }

    companion object {
        /** Those with something in them; the area only where one node's cells differ in it, else it is in the headings. */
        fun of(groups: List<CellGroup>): List<CellColumn> = entries.filter { column ->
            when (column) {
                CELL -> true
                AREA -> groups.any { it.areas.size > 1 }
                else -> groups.any { group -> group.cells.any { column.of(it) != null } }
            }
        }
    }
}

private fun areaTitle(tech: CellTech): String = if (tech == CellTech.GSM || tech == CellTech.UMTS) "LAC" else "TAC"

private fun Int.shown(): String? = if (this >= 0) toString() else null

/**
 * The cells of a site's card. All [groups] have the same columns, as wide as what is in them, so they stand under one
 * another. [marked] cells are highlighted, and the first of them is what [intoView] scrolls to.
 */
@Composable
internal fun SiteCellTable(groups: List<CellGroup>, marked: Set<FileCell>, firstMarked: FileCell?, intoView: BringIntoViewRequester, modifier: Modifier = Modifier) {
    val columns = remember(groups) { CellColumn.of(groups) }
    val techs = remember(groups) { groups.map { it.tech }.distinct() }
    val titles = techs.associateWith { tech -> columns.map { it.title(tech) } }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val widths = remember(groups, titles, density) {
        columns.mapIndexed { at, column ->
            // Digits are all of one width.
            val values = groups.flatMap { group -> group.cells.mapNotNull { column.of(it) } }.distinctBy { it.replace(DIGIT, "0") }
            val widest = maxOf(titles.values.maxOf { measurer.measure(it[at], HEAD).size.width }, values.maxOfOrNull { measurer.measure(it, VALUE).size.width } ?: 0)
            with(density) { widest.toDp() }
        }
    }
    val shown = columns.mapIndexed { at, column -> key(column) { animateDpAsState(widths[at], tween(WIDTH_MS), label = "cell column").value } }

    BoxWithConstraints(modifier) {
        // The room left over is between the columns; where there is none, all the sections scroll sideways as one.
        val least = widths.fold(PLATE_PAD * 2 + GAP * (columns.size - 1)) { all, width -> all + width }
        Sections(groups, titles, columns, shown, least.takeIf { it > maxWidth }, marked, firstMarked, intoView)
    }
}

@Composable
private fun Sections(
    groups: List<CellGroup>, titles: Map<CellTech, List<String>>, columns: List<CellColumn>, widths: List<Dp>, scrolled: Dp?, marked: Set<FileCell>, firstMarked: FileCell?,
    intoView: BringIntoViewRequester,
) {
    val colors = appColors
    val highlights = LocalHighlights.current.at(HighlightPlace.MAP)
    val sideways = rememberScrollState()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        groups.forEachIndexed { index, group ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${group.tech.title} · ${group.cells.size}", style = AppType.smSemibold, color = colors.foreground, modifier = Modifier.alignByBaseline())
                    val area = group.areas.singleOrNull()?.takeIf { CellColumn.AREA !in columns }?.let { "${areaTitle(group.tech)} $it" }
                    Text(listOfNotNull(group.name.ifEmpty { null }, area).joinToString(" · "), style = AppType.sm, color = colors.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).alignByBaseline())
                    group.collected?.let { Text(stringResource(R.string.file_site_collected, dayText(it)), style = AppType.xs, color = colors.brandBlue, maxLines = 1, modifier = Modifier.alignByBaseline()) }
                }
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(colors.muted.copy(alpha = 0.5f))
                        .then(if (scrolled != null) Modifier.horizontalScroll(sideways).width(scrolled) else Modifier).padding(vertical = 4.dp),
                ) {
                    // The columns go on from the group before, unless they are called something else.
                    val title = titles.getValue(group.tech)
                    if (index == 0 || titles.getValue(groups[index - 1].tech) != title) Line(widths, title, head = true) { colors.mutedForeground }
                    for (each in group.cells) {
                        val cell = each.cell
                        val found = cell in marked
                        Column(
                            Modifier.fillMaxWidth().then(if (found) Modifier.background(colors.primary.copy(alpha = 0.18f)) else Modifier)
                                .then(if (found && cell == firstMarked) Modifier.bringIntoViewRequester(intoView) else Modifier),
                        ) {
                            Line(widths, columns.map { it.of(each) ?: "—" }, head = false) { at ->
                                when (columns[at]) {
                                    CellColumn.BAND -> each.bandKeys.fold(colors.foreground) { ink, band -> highlights.tint(ink, band) }
                                    CellColumn.CHANNEL -> highlights.tint(colors.foreground, null, each.channelKey)
                                    else -> colors.foreground
                                }
                            }
                            if (group.collected == null) each.collected?.let { Note(collectedText(it), colors.brandBlue) }
                            if (cell.name.isNotEmpty() && cell.name != group.site.name) Note(cell.name, colors.mutedForeground)
                        }
                    }
                }
            }
        }
    }
}

/** [values], each in its [ink] and in the middle of a column as wide as its [widths], with equal gaps between. */
@Composable
private fun Line(widths: List<Dp>, values: List<String>, head: Boolean, ink: (Int) -> Color) {
    Row(Modifier.fillMaxWidth().padding(horizontal = PLATE_PAD, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        values.forEachIndexed { at, value ->
            Text(value, style = if (head) HEAD else VALUE, color = ink(at), maxLines = 1, softWrap = false, textAlign = TextAlign.Center, modifier = Modifier.width(widths[at]))
        }
    }
}

/** A line under a cell's row. */
@Composable
private fun Note(text: String, color: Color) =
    Text(text, style = AppType.xs, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = PLATE_PAD, end = PLATE_PAD, bottom = 4.dp))

@Composable
private fun collectedText(found: CollectedOnSite): String {
    val day = dayText(found.cell.last)
    val was = changes(found).joinToString(" · ") { (name, was) -> "$name $was" }
    return if (was.isEmpty()) stringResource(R.string.file_site_collected, day) else stringResource(R.string.file_site_collected_was, day, was)
}

private val VALUE = AppType.xs.copy(fontFeatureSettings = "tnum")
private val HEAD = AppType.xsMedium.copy(fontFeatureSettings = "tnum")
private val DIGIT = Regex("\\d")

private val PLATE_PAD = 12.dp

/** Between two columns at least. */
private val GAP = 8.dp
private const val WIDTH_MS = 220
