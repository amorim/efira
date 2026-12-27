package com.efira.app.ui.modem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.CellRole
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.ui.settings.SelectField
import com.efira.app.ui.settings.SelectOption
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * Row limits of the cell tables, serving cells included (see [fewest]); 0 shows every cell. Defaults are 8, and 6 for
 * NR beside an LTE anchor. [dense], [shade] and [beams] are CellTable display options.
 */
@Immutable
internal data class TableRows(
    val nrNsa: Int = 6, val nrSa: Int = 8, val lte: Int = 8, val older: Int = 8, val dense: Boolean = false, val shade: Boolean = false,
    val beams: Boolean = false,
) {
    /** Row limit of the [rat] table; for NR it depends on [standalone] (SA, or beside an LTE anchor). */
    fun of(rat: Rat, standalone: Boolean): Int = when (rat) {
        Rat.NR -> if (standalone) nrSa else nrNsa
        Rat.LTE -> lte
        else -> older
    }
}

/** Provided along with the page size by ModemSized. */
internal val LocalTableRows = staticCompositionLocalOf { TableRows() }

/** Row limit choices; 0 means all. */
internal val TABLE_ROW_CHOICES = listOf(0, 4, 5, 6, 7, 8, 10, 12, 16)

/**
 * Cuts a cell table to [most] rows: serving cells first, then the strongest neighbours (RSRP, RSCP, else RSSI) in
 * their original order. 0 keeps all.
 */
internal fun fewest(rows: List<ResolvedCell>, most: Int): List<ResolvedCell> {
    if (most <= 0 || rows.size <= most) return rows
    // Serving cells come first but take at most half: NR-DC's eight carriers (n77 + seven n261) would leave no neighbours.
    val room = maxOf(most - rows.count { it.cell.role != CellRole.NEIGHBOUR }, most / 2)
    val kept = rows.withIndex()
        .filter { it.value.cell.role == CellRole.NEIGHBOUR }
        .sortedByDescending { it.value.cell.rsrp ?: it.value.cell.rssi ?: Double.NEGATIVE_INFINITY }
        .take(room)
        .mapTo(HashSet()) { it.index }
    return rows.filterIndexed { index, row -> row.cell.role != CellRole.NEIGHBOUR || index in kept }
}

/** The tables' row limits, a field each under its name. */
@Composable
internal fun TableRowsOption(tables: List<Pair<String, InScope<Int>>>) {
    val all = stringResource(R.string.modem_rows_all)
    val options = TABLE_ROW_CHOICES.map { SelectOption(it, if (it == 0) all else it.toString()) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ScopedTitle(stringResource(R.string.modem_rows), together(tables.map { it.second }))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((name, state) in tables) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(name, style = AppType.xs, color = appColors.mutedForeground, maxLines = 1)
                    SelectField(state.value, options, state::set, marked = state.own)
                }
            }
        }
    }
}
