package com.efira.app.ui.modem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.core.NrCellIdFormat
import com.efira.app.core.PciFormat
import com.efira.app.core.Settings
import com.efira.app.modem.GnbLengthInfo
import com.efira.app.modem.GnbLengths
import com.efira.app.modem.NciSplit
import com.efira.app.modem.Rat

/**
 * How NR cell identities are written: the chosen format and the gNB ID length to split at, either fixed or, on auto,
 * the network's as learned by [GnbLengths] (24 bits until known).
 */
@Immutable
class NciShow(val format: NrCellIdFormat, private val picked: Int, private val learned: Map<String, GnbLengthInfo>) {
    /** gNB ID length for splitting this network's NCIs. */
    fun bits(mcc: String?, mnc: String?): Int =
        if (picked != Settings.GNB_LENGTH_AUTO) picked else GnbLengths.key(mcc, mnc)?.let { learned[it]?.bits } ?: NciSplit.DEFAULT

    val title: String get() = if (format.split) "gNB / Cell" else "Cell ID"

    /** A gNB number in the format's base. */
    fun number(value: Long): String = if (format.hex) value.toString(16).uppercase() else value.toString()

    fun write(nci: Long, mcc: String?, mnc: String?): String = NciSplit.format(nci, format, bits(mcc, mnc))

    /** The whole NCI in the format's base. */
    fun whole(nci: Long): String = NciSplit.format(nci, if (format.hex) NrCellIdFormat.HEX else NrCellIdFormat.DECIMAL, NciSplit.DEFAULT)

    /** The NCI split into gNB and cell, in the format's base. */
    fun split(nci: Long, mcc: String?, mnc: String?): String =
        NciSplit.format(nci, if (format.hex) NrCellIdFormat.GNB_CELL_HEX else NrCellIdFormat.GNB_CELL, bits(mcc, mnc))
}

/** Provided along with the page size by ModemSized. */
val LocalNciShow = staticCompositionLocalOf { NciShow(NrCellIdFormat.GNB_CELL, Settings.GNB_LENGTH_AUTO, emptyMap()) }

/** NR identity format for the SIM in [slot]: its own settings, else those for all SIMs. */
@Composable
internal fun rememberNciShow(services: EfiraApp.Services, slot: Int?): NciShow {
    val format = services.settings.nrCellIdFormat.collect(slot)
    val picked = services.settings.gnbLength.collect(slot)
    val learned by services.modem.gnbLengths.state.collectAsStateWithLifecycle()
    return remember(format, picked, learned) { NciShow(format, picked, learned) }
}

/** PCI format, provided along with the page size by ModemSized. */
val LocalPciFormat = staticCompositionLocalOf { PciFormat.PCI_PHYID }

/**
 * A PCI in the chosen format. UMTS scrambling codes stay as they are; a GSM BSIC is written as NCC and BCC, one digit
 * each ("21" for NCC 2, BCC 1).
 */
internal fun PciFormat.id(rat: Rat, value: Int): String = when (rat) {
    Rat.LTE, Rat.NR -> write(value)
    Rat.GSM -> "${(value shr 3) and 7}${value and 7}"
    else -> value.toString()
}
