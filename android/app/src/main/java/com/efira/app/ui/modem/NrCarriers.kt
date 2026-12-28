package com.efira.app.ui.modem

import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.qc.DiagNrCarrier

// No Compose in this file: the log viewers' engine calls it without the library.

/** True on standalone NR (SA). */
internal fun sa(sim: ResolvedSim): Boolean = sim.sim.mode == NetworkMode.NR_SA || sim.primary?.cell?.rat == Rat.NR

/**
 * The NR carriers of the aggregation, PCell first. If the modem marks none as primary (Qualcomm helpers before B823
 * when QMI's serving cell matched none), the first carrier not marked as an SCell is taken as the PCell.
 */
internal fun nrCarriers(sim: ResolvedSim): List<DiagNrCarrier> {
    val nr = sim.sim.diag?.nr.orEmpty()
    if (nr.any { it.pcell == true }) return nr.sortedBy { if (it.pcell == true) 0 else 1 }
    val first = nr.indexOfFirst { it.pcell != false }
    return nr.mapIndexed { index, carrier -> carrier.copy(pcell = index == first) }.sortedBy { if (it.pcell == true) 0 else 1 }
}

/** [leg]: the carriers are an NR leg beside LTE, whose first one is the PSCell. */
internal fun nrTitle(carrier: DiagNrCarrier, index: Int, leg: Boolean = false) = if (carrier.pcell != true) "SCell $index" else if (leg) "PSCell" else "PCell"

/** Like [nrTitle], but NR-DC's secondary-group SpCell ([DiagNrCarrier.pscell]) is "PSCell", not an SCell. */
internal fun nrTitles(list: List<DiagNrCarrier>, leg: Boolean = false): List<String> {
    val pscell = list.indexOfFirst { it.pscell }
    var scell = 0
    return list.mapIndexed { index, carrier ->
        when {
            carrier.pcell == true -> nrTitle(carrier, 0, leg)
            index == pscell -> "PSCell"
            else -> "SCell ${++scell}"
        }
    }
}
