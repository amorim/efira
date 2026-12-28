package com.efira.app.ui.modem

import com.efira.app.modem.NrCsiReport
import com.efira.app.modem.NrPanel
import com.efira.app.modem.NrPmi
import com.efira.app.modem.NrPrecoder
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Sample
import com.efira.app.modem.qc.DiagNrCarrier

// No Compose in this file: the log viewers' engine calls it without the library.

/** How long the beams the phone asked for stay as a trail, and how long the last report stands for a second without one. */
internal const val TRAIL_MS = 10_000L
private const val PMI_HOLD_MS = 5_000L

/** Most SSB beams listed: FR2 has 64 places, of which only the strongest heard ones are. */
internal const val MOST_BEAMS = 8

/** What is known of one NR carrier's beams at a reading. */
internal class CarrierBeams(
    val carrier: DiagNrCarrier,
    val title: String,
    /** Its place among the reading's carriers, which picks its colour. */
    val index: Int,
    /** RSRP by SSB index: the serving beam's and those of the same cell the modem lists beside it. */
    val heard: Map<Int, Double>,
    val pmi: NrPmi?,
    val report: NrCsiReport?,
    val precoder: NrPrecoder?,
    /** By grid place (row × columns + column): how much of [TRAIL_MS] the beam was asked for, newer more, 1 at most. */
    val trail: Map<Int, Float>,
    /** The share of [TRAIL_MS]'s reports that chose each CSI-RS beam, %; null without a choice or a report. */
    val resources: List<Double>?,
) {
    val panel: NrPanel? get() = report?.panel
    val known: Boolean get() = carrier.ssbBeams != null || report != null || pmi != null || heard.size > 1

    /** The SSB beams to list: those the cell sends, or where RRC has not told, those heard. */
    val beams: List<Int>
        get() {
            val sent = carrier.ssbBeams?.let { all -> (0 until all.slots).filter { it in all } } ?: heard.keys.sorted()
            return if (sent.size <= MOST_BEAMS) sent else heard.entries.sortedByDescending { it.value }.take(MOST_BEAMS).map { it.key }.sorted()
        }
}

/** The beams of [sim]'s NR carriers of which anything is known, PCell first; [history] ends at the reading shown. */
internal fun beamsOf(sim: ResolvedSim, history: List<Sample>, leg: Boolean): List<CarrierBeams> {
    val now = history.lastOrNull()?.at ?: 0L
    val recent = history.takeLastWhile { it.at > now - TRAIL_MS }
    val carriers = nrCarriers(sim)
    val titles = nrTitles(carriers, leg)
    return carriers.mapIndexed { index, c ->
        val heard = HashMap<Int, Double>()
        for (cell in sim.sim.cells) {
            if (cell.rat != Rat.NR || cell.pci != c.pci || cell.arfcn?.toLong() != c.arfcn) continue
            heard[cell.beam ?: continue] = cell.rsrp ?: continue
        }
        if (c.ssb != null && c.rsrp != null) heard[c.ssb] = c.rsrp
        fun Sample.asked(): NrPmi? = pmis?.firstOrNull { it.pci == c.pci && it.arfcn == c.arfcn }?.pmi
        val pmi = c.pmi ?: recent.lastOrNull { it.at > now - PMI_HOLD_MS && it.asked() != null }?.asked()
        val report = c.beamSetup?.reportOf(pmi)
        val panel = report?.panel
        val told = if (report == null) emptyList() else recent.mapNotNull { sample -> sample.asked()?.takeIf { it.report == null || it.report == report.id }?.let { sample.at to it } }
        val trail = HashMap<Int, Float>()
        if (panel != null) for ((at, one) in told) {
            val asked = one.on(panel) ?: continue
            val fresh = 1f - (now - at) / (TRAIL_MS * 1.1f)
            for (column in asked.column until asked.column + asked.width) trail.merge(asked.row * panel.columns + column % panel.columns, fresh, Float::plus)
        }
        val most = trail.values.maxOrNull()
        val count = report?.beams?.takeIf { it > 1 }
        val chosen = if (count == null) emptyList() else told.mapNotNull { (_, one) -> one.cri?.takeIf { it < count } }
        CarrierBeams(
            c, titles[index], index, heard, pmi, report, panel?.let { pmi?.on(it) }, if (most == null) trail else trail.mapValues { it.value / most },
            count?.let { List(it) { cri -> if (chosen.isEmpty()) 0.0 else chosen.count { it == cri } * 100.0 / chosen.size } }?.takeIf { chosen.isNotEmpty() },
        )
    }.filter { it.known }
}
