package com.efira.app.ui.files

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.CellFileParser
import com.efira.app.core.CellKey
import com.efira.app.core.CollectedCell
import com.efira.app.modem.CollectedOnSite
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * The collected [cells] of a mast, to pick those that stand elsewhere and go on with [onSplit]: not all of them, that is what
 * «Move» is for.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SplitCells(cells: List<CollectedOnSite>, onSplit: (Set<CellKey>) -> Unit) {
    val colors = appColors
    var picked by remember { mutableStateOf(emptySet<CellKey>()) }
    val nodes = remember(cells) { cells.map { it.cell }.sortedWith(compareBy({ it.tech }, { it.node }, { it.cell })).groupBy { it.nodeKey } }
    // One may have gone meanwhile.
    val going = cells.mapNotNullTo(LinkedHashSet()) { on -> on.cell.key.takeIf { it in picked } }
    Column(
        Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).fillMaxWidth().background(colors.muted.copy(alpha = 0.5f), RoundedCornerShape(10.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(R.string.file_split_hint), style = AppType.xs, color = colors.mutedForeground)
        for ((node, own) in nodes) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (nodes.size > 1) Text(CollectedCell.nameOf(node), style = AppType.xsSemibold, color = colors.foreground, maxLines = 1)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (cell in own) SplitChip(cell, cell.key in picked) { picked = if (cell.key in picked) picked - cell.key else picked + cell.key }
            }
        }
        SetButton(stringResource(R.string.file_split_place), { onSplit(going) }, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY, enabled = going.isNotEmpty() && going.size < cells.size)
    }
}

/** «B3 · 1 (120)»: the band, the number and the PCI. */
@Composable
private fun SplitChip(cell: CollectedCell, picked: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val ink by animateColorAsState(if (picked) colors.primary else colors.foreground, tween(PICK_MS), label = "split chip ink")
    Row(
        Modifier.semantics { toggleableState = ToggleableState(picked) }.chip(picked, onClick, Role.Checkbox).padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text("${CellFileParser.bandOf(cell.tech, cell.channel) ?: cell.tech.title} · ${cell.cell}", style = AppType.xsMedium.copy(fontFeatureSettings = "tnum"), color = ink, maxLines = 1)
        if (cell.code >= 0) Text("(${cell.code})", style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1)
    }
}

private const val PICK_MS = 180
