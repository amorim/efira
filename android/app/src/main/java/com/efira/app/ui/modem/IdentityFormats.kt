package com.efira.app.ui.modem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.core.CellIdFormat
import com.efira.app.core.NrCellIdFormat
import com.efira.app.core.NumberFormat
import com.efira.app.core.PciFormat
import com.efira.app.core.Settings
import com.efira.app.modem.GnbLengthInfo
import com.efira.app.modem.GnbLengths
import com.efira.app.modem.NciSplit
import com.efira.app.modem.ResolvedSim
import com.efira.app.ui.settings.SelectField
import com.efira.app.ui.settings.SelectOption
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * How the cells' identities are written: a row per technology, each field a made-up identity in the format picked. LTE and
 * 5G share the PCI's and the TAC's.
 */
@Composable
internal fun IdentityFormats(services: EfiraApp.Services, scope: Int?, sim: ResolvedSim?) {
    val settings = services.settings
    val pci = settings.pciFormat.inScope(scope)
    val tac = settings.tacFormat.inScope(scope)
    val nr = settings.nrCellIdFormat.inScope(scope)
    val gnb = settings.gnbLength.inScope(scope)
    val lte = settings.lteCellIdFormat.inScope(scope)
    val wcdmaLac = settings.wcdmaLacFormat.inScope(scope)
    val wcdma = settings.wcdmaCellIdFormat.inScope(scope)
    val gsmLac = settings.gsmLacFormat.inScope(scope)
    val gsm = settings.gsmCellIdFormat.inScope(scope)
    val learned by services.modem.gnbLengths.state.collectAsStateWithLifecycle()
    val network = sim?.primary?.cell
    val bits = NciShow(nr.value, gnb.value, learned).bits(network?.mcc, network?.mnc)

    val decimal = stringResource(R.string.modem_nci_decimal)
    val hex = stringResource(R.string.modem_nci_hex)
    fun numbers(value: Long) = NumberFormat.entries.map { SelectOption(it, if (it == NumberFormat.HEX) hex else decimal, hint = it.write(value)) }
    @Composable
    fun pcis(value: Int) = PciFormat.entries.map { format ->
        val name = when (format) {
            PciFormat.DECIMAL -> decimal
            PciFormat.HEX -> hex
            PciFormat.GROUP_PHYID -> stringResource(R.string.modem_pci_group_phyid)
            PciFormat.PCI_PHYID -> stringResource(R.string.modem_pci_pci_phyid)
        }
        SelectOption(format, name, hint = format.write(value))
    }
    @Composable
    fun cells(value: Long, own: Int, split: Int, splitHex: Int) = CellIdFormat.entries.map { format ->
        val name = when (format) {
            CellIdFormat.DECIMAL -> decimal
            CellIdFormat.HEX -> hex
            CellIdFormat.SPLIT -> stringResource(split)
            CellIdFormat.SPLIT_HEX -> stringResource(splitHex)
        }
        SelectOption(format, name, hint = format.write(value, own))
    }
    val ncis = NrCellIdFormat.entries.map { format ->
        val name = when (format) {
            NrCellIdFormat.DECIMAL -> decimal
            NrCellIdFormat.HEX -> hex
            NrCellIdFormat.GNB_CELL -> stringResource(R.string.modem_nci_gnb_cell)
            NrCellIdFormat.GNB_CELL_HEX -> stringResource(R.string.modem_nci_gnb_cell_hex)
        }
        SelectOption(format, name, hint = NciSplit.format(NR_CELL, format, bits))
    }

    ScopedTitle(stringResource(R.string.customize_ids), together(listOf(pci, tac, nr, gnb, lte, wcdmaLac, wcdma, gsmLac, gsm)), Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp))
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Spacer(Modifier.width(NAME_WIDTH))
            Heading("PCI", PCI_WEIGHT)
            Heading("TAC, LAC", AREA_WEIGHT)
            Heading("Cell ID", CELL_WEIGHT)
        }
        Technology("5G") {
            Format(pci, pcis(NR_PCI), PCI_WEIGHT)
            Format(tac, numbers(TAC), AREA_WEIGHT)
            Format(nr, ncis, CELL_WEIGHT)
        }
        Technology("LTE") {
            Format(pci, pcis(LTE_PCI), PCI_WEIGHT)
            Format(tac, numbers(TAC), AREA_WEIGHT)
            Format(lte, cells(LTE_CELL, IdFormats.LTE_CELL_BITS, R.string.modem_cell_enb, R.string.modem_cell_enb_hex), CELL_WEIGHT)
        }
        Technology("3G") {
            Spacer(Modifier.weight(PCI_WEIGHT))
            Format(wcdmaLac, numbers(LAC), AREA_WEIGHT)
            Format(wcdma, cells(WCDMA_CELL, IdFormats.WCDMA_CELL_BITS, R.string.modem_cell_rnc, R.string.modem_cell_rnc_hex), CELL_WEIGHT)
        }
        Technology("2G") {
            Spacer(Modifier.weight(PCI_WEIGHT))
            Format(gsmLac, numbers(LAC), AREA_WEIGHT)
            Format(gsm, numbers(GSM_CELL), CELL_WEIGHT)
        }
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        ScopedTitle(stringResource(R.string.modem_gnb_length), gnb, Modifier.weight(1f).padding(end = 12.dp))
        val own = GnbLengths.bits(network?.mcc, network?.mnc, learned)
        fun split(length: Int) = "$length + ${NciSplit.NCI_BITS - length}"
        SelectField(
            gnb.value,
            listOf(SelectOption(Settings.GNB_LENGTH_AUTO, stringResource(R.string.modem_gnb_length_auto), hint = split(own))) + NciSplit.LENGTHS.map { SelectOption(it, split(it)) },
            gnb::set, Modifier.width(120.dp), marked = gnb.own,
        )
    }
    gnbStatus(network?.mcc, network?.mnc, sim?.let { it.operator?.title ?: it.sim.carrier.ifEmpty { null } }, learned)?.let { RowNote(it, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)) }
}

/** What the network's gNB ID length on auto is and where it comes from; null without a network. */
@Composable
private fun gnbStatus(mcc: String?, mnc: String?, network: String?, learned: Map<String, GnbLengthInfo>): String? {
    @Composable
    fun bits(count: Int) = pluralStringResource(R.plurals.modem_bits, count, count)
    @Composable
    fun split(gnb: Int) = stringResource(R.string.modem_gnb_length_split, bits(gnb), bits(NciSplit.NCI_BITS - gnb))
    val plmn = GnbLengths.key(mcc, mnc) ?: return null
    val info = learned[plmn]
    val auto = GnbLengths.bits(mcc, mnc, learned)
    val name = plmn.replace('-', ' ').let { code -> network?.let { "$it ($code)" } ?: code }
    val guess = info?.guess
    return when {
        info?.broadcast != null -> stringResource(R.string.modem_gnb_auto_broadcast, name, split(info.broadcast))
        GnbLengths.known(mcc, mnc) != null -> stringResource(R.string.modem_gnb_auto_known, name, split(auto))
        guess != null && guess.sure -> stringResource(R.string.modem_gnb_auto_cells, name, split(guess.bits), guess.gnbs)
        GnbLengths.likely(mcc, mnc) != null -> stringResource(R.string.modem_gnb_auto_likely, name, split(auto))
        guess != null -> stringResource(R.string.modem_gnb_auto_few, name, split(auto), split(guess.bits), guess.gnbs, NciSplit.ENOUGH_GNBS)
        info != null && info.ncis > 0 -> stringResource(R.string.modem_gnb_auto_unclear, name, split(auto), info.ncis)
        else -> stringResource(R.string.modem_gnb_auto_none, name, split(auto))
    }
}

@Composable
private fun RowScope.Heading(text: String, weight: Float) =
    Text(text, style = AppType.xs, color = appColors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weight))

@Composable
private fun Technology(name: String, fields: @Composable RowScope.() -> Unit) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(name, style = AppType.xsSemibold, color = appColors.mutedForeground, maxLines = 1, modifier = Modifier.width(NAME_WIDTH))
    fields()
}

/** A field showing its example in the format picked; the list names the formats. */
@Composable
private fun <T> RowScope.Format(state: InScope<T>, options: List<SelectOption<T>>, weight: Float) =
    SelectField(state.value, options, state::set, Modifier.weight(weight), shown = options.firstOrNull { it.value == state.value }?.hint, marked = state.own)

private val NAME_WIDTH = 34.dp
private const val PCI_WEIGHT = 0.95f
private const val AREA_WEIGHT = 0.95f
private const val CELL_WEIGHT = 1.4f

private const val NR_PCI = 494
private const val LTE_PCI = 503
private const val TAC = 49_401L
private const val LAC = 3_012L
/** gNB 123456 at 24 bits, cell 21. */
private const val NR_CELL = (123_456L shl 12) or 21L
/** eNB 105005, cell 21. */
private const val LTE_CELL = (105_005L shl 8) or 21L
/** RNC 461, cell 1234. */
private const val WCDMA_CELL = (461L shl 16) or 1_234L
private const val GSM_CELL = 21_573L
