package com.efira.app.modem

import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.downMbps
import com.efira.app.modem.qc.nrDownMbps
import com.efira.app.modem.qc.nrUpMbps
import com.efira.app.modem.qc.upMbps
import kotlin.math.log10
import kotlin.math.roundToInt

/** Default chart window: the last two minutes, regardless of the reading rate. */
internal const val HISTORY_MS = 120_000L

/** Maximum chart zoom-out; the session keeps chart readings this far back. */
internal const val CHART_KEEP_MS = 600_000L

/**
 * Space the charts keep right of the shown moment, so the cursor stays off the edge: empty when live, filled with
 * later data when replaying a log.
 */
internal const val AHEAD_MS = 20_000L

/** Maximum readings in [CHART_KEEP_MS] (four a second), so charts can take them without scanning the whole session. */
internal const val HISTORY_MOST = 2_400

/** One SIM's chart values from one reading; the session keeps them all (ModemSession.history). */
class Sample(
    val at: Long,
    val cellId: Long?,
    val rsrp: Double?,
    val rsrq: Double?,
    val sinr: Double?,
    val rssi: Double?,
    /** The first SCell's values. */
    val s1Rsrp: Double?,
    val s1Sinr: Double?,
    val s1Rssi: Double?,
    /** PUSCH transmit power; the phone's as its source gives it where that names no channel. */
    val pusch: Double?,
    val down: Double?,
    val up: Double?,
    val rbs: Double?,
    /** Transport blocks per modulation over the second, all carriers summed. */
    val mods: List<Long>?,
    val ulMods: List<Long>?,
    val ranks: List<Long>?,
    /** NR's share of [down] and [up] in EN-DC; null without NR. */
    val nrDown: Double? = null,
    val nrUp: Double? = null,
    /** The EN-DC NR leg's SS-RSRP and SS-SINR; null without a leg. */
    val nrRsrp: Double? = null,
    val nrSinr: Double? = null,
    /** The NR leg's SS-RSRQ, RSSI and PUSCH transmit power (for colouring map tracks in NSA). */
    val nrRsrq: Double? = null,
    val nrRssi: Double? = null,
    val nrPusch: Double? = null,
    /** The serving cell's technology; LTE in NSA too (the NR leg is in the nr* fields). */
    val rat: Rat? = null,
    /** Each LTE carrier's [rxDifference], PCell first. */
    val rxDifferences: List<Double?>? = null,
    /** GSM in a call: RxQual-sub from the SACCH report (0–7). */
    val rxQual: Double? = null,
    /** LTE: the serving cell's timing advance, in its source's steps ([taStepM]); null where no distance ([RadioCell.advanceUnsure]). */
    val ta: Int? = null,
    /** The serving cell's band ([bandOf]): LTE and NR by number, UMTS by its band number, GSM by MHz (900, 1800). */
    val band: Int? = null,
    /** The EN-DC NR leg's band; null without a leg. */
    val nrBand: Int? = null,
    /** LTE and NR: the serving cell's downlink width, and its antenna ports ([com.efira.app.core.CellDetails]). */
    val widthKhz: Int? = null,
    val ports: Int? = null,
    /** The precoders the phone asked for, by NR carrier; null without any. */
    val pmis: List<NrPmiOf>? = null,
)

/**
 * The sample with its boxed numbers and lists taken from [pool]: a session keeps every sample, and their values repeat
 * (a few thousand distinct per field over 8 hours). Every field must be passed on (ValuePoolTest checks).
 */
internal fun Sample.pooled(pool: ValuePool) = Sample(
    at = at, cellId = pool.of(cellId), rsrp = pool.of(rsrp), rsrq = pool.of(rsrq), sinr = pool.of(sinr), rssi = pool.of(rssi),
    s1Rsrp = pool.of(s1Rsrp), s1Sinr = pool.of(s1Sinr), s1Rssi = pool.of(s1Rssi),
    pusch = pool.of(pusch), down = pool.of(down), up = pool.of(up), rbs = pool.of(rbs),
    mods = pool.of(mods), ulMods = pool.of(ulMods), ranks = pool.of(ranks),
    nrDown = pool.of(nrDown), nrUp = pool.of(nrUp), nrRsrp = pool.of(nrRsrp), nrSinr = pool.of(nrSinr),
    nrRsrq = pool.of(nrRsrq), nrRssi = pool.of(nrRssi), nrPusch = pool.of(nrPusch),
    rat = rat, rxDifferences = pool.of(rxDifferences), rxQual = pool.of(rxQual), ta = pool.of(ta),
    band = pool.of(band), nrBand = pool.of(nrBand), widthKhz = pool.of(widthKhz), ports = pool.of(ports),
    pmis = pool.of(pmis),
)

/** A cell's band: the modem's, else the one holding its channel ([RadioCell.bandName]). */
private fun bandOf(cell: RadioCell): Int? = cell.band ?: cell.bandName?.drop(1)?.toIntOrNull()

/** RSRP of a carrier on the second receive chain minus the first; null without both. */
internal fun rxDifference(carrier: DiagCarrier): Double? {
    val chains = carrier.rsrpRx ?: return null
    val first = chains.getOrNull(0) ?: return null
    val second = chains.getOrNull(1) ?: return null
    return second - first
}

/**
 * RSSI from RSRP and RSRQ over the carrier's RBs (RSRQ = N × RSRP / RSSI, 36.214). Qualcomm's own (0xB193) differs from
 * it by 0.0 dB in the median, 0.3 dB one sigma.
 */
internal fun rssiOf(carrier: DiagCarrier, rsrp: Double? = carrier.rsrp, rsrq: Double? = carrier.rsrq): Double? = rssiOf(rsrp, rsrq, carrier.bandwidthMhz)

internal fun rssiOf(rsrp: Double?, rsrq: Double?, bandwidthMhz: Double?): Double? {
    val blocks = (bandwidthMhz ?: return null) * 5
    if (rsrp == null || rsrq == null || blocks <= 0) return null
    return rsrp - rsrq + 10 * log10(blocks)
}

private fun sum(lists: List<List<Long>?>): List<Long>? {
    val present = lists.filterNotNull()
    if (present.isEmpty()) return null
    return List(present.maxOf { it.size }) { index -> present.sumOf { it.getOrElse(index) { 0 } } }
}

/** Past a handover the diagnostics may still be the last cell's. */
private fun DiagCarrier.isOf(cell: RadioCell): Boolean = pci == cell.pci && earfcn == cell.arfcn?.toLong()
private fun DiagNrCarrier.isOf(cell: RadioCell): Boolean = pci == cell.pci && arfcn == cell.arfcn?.toLong()

private fun pmis(nr: List<DiagNrCarrier>): List<NrPmiOf>? = nr.mapNotNull { c -> c.pmi?.let { NrPmiOf(c.pci, c.arfcn, it) } }.ifEmpty { null }

internal fun sampleOf(at: Long, sim: SimRadio): Sample? {
    val cell = sim.primary ?: return null
    val diag = sim.diag
    val carriers = diag?.carriers.orEmpty()
    val first = carriers.firstOrNull { it.slot == 0 }
    val second = carriers.firstOrNull { it.slot > 0 && (it.state ?: 0) > 0 }
    val leg = if (cell.rat == Rat.LTE) sim.secondary.firstOrNull { it.rat == Rat.NR } else null
    if (cell.rat == Rat.NR) {
        // SA: the NR carriers form the aggregation; the PCell carries the cell group's values.
        val nr = diag?.nr.orEmpty()
        val pcell = nr.firstOrNull { it.pcell == true }
        val scell = sim.secondary.firstOrNull { it.rat == Rat.NR }
        return Sample(
            at = at, cellId = cell.cellId, rsrp = cell.rsrp, rsrq = cell.rsrq, sinr = cell.sinr, rssi = cell.rssi,
            s1Rsrp = scell?.rsrp, s1Sinr = scell?.sinr, s1Rssi = scell?.rssi,
            pusch = pcell?.ulPower ?: diag?.totals?.nrTxPower, down = diag?.downMbps, up = diag?.upMbps, rbs = pcell?.rbs,
            mods = pcell?.mods, ulMods = pcell?.ulMods, ranks = null, rat = Rat.NR, band = bandOf(cell),
            widthKhz = cell.bandwidthKhz ?: pcell?.takeIf { it.isOf(cell) }?.bandwidthMhz?.times(1000), ports = pcell?.takeIf { it.isOf(cell) }?.csiPorts,
            pmis = pmis(nr),
        )
    }
    if (cell.rat == Rat.WCDMA) {
        val wcdma = diag?.wcdma
        val dlMods = wcdma?.hsdpa?.mods?.let { m -> if (m.size == 3) m + listOf(0L, 0L) else m }
        val secondary = sim.secondary.firstOrNull { it.rat == Rat.WCDMA }
        return Sample(
            at = at, cellId = cell.cellId, rsrp = cell.rsrp, rsrq = cell.rsrq, sinr = wcdma?.sir, rssi = cell.rssi ?: wcdma?.rssi,
            s1Rsrp = secondary?.rsrp, s1Sinr = null, s1Rssi = secondary?.rssi ?: wcdma?.rssiSecondary,
            pusch = wcdma?.txPower,
            down = wcdma?.hsdpa?.mbps ?: wcdma?.rlcDownMbps,
            up = wcdma?.hsupa?.mbps ?: wcdma?.rlcUpMbps,
            rbs = wcdma?.hsdpa?.codes,
            mods = dlMods, ulMods = null, ranks = null, rat = Rat.WCDMA, band = bandOf(cell),
        )
    }
    if (cell.rat == Rat.GSM) {
        // GSM: RxLev and C/I; in a call RxQual and the network-ordered TX power, else the phone's own; with GPRS user data
        // rates (RLC rates where the modem doesn't count user data: Shannon).
        val gprs = diag?.gprs
        val dedicated = diag?.gsm?.dedicated
        val ordered = dedicated?.txLevel?.let { gsmPowerDbm(it, dedicated.arfcn ?: cell.arfcn, cell.mcc) }
        return Sample(
            at = at, cellId = cell.cellId, rsrp = null, rsrq = null, sinr = diag?.gsm?.ci, rssi = cell.rssi,
            s1Rsrp = null, s1Sinr = null, s1Rssi = null,
            pusch = (ordered ?: gprs?.txDbm ?: diag?.gsm?.txDbm)?.toDouble(), down = (gprs?.dlKbps ?: gprs?.dlRlcKbps)?.div(1000), up = (gprs?.ulKbps ?: gprs?.ulRlcKbps)?.div(1000), rbs = null,
            mods = null, ulMods = null, ranks = null, rxQual = dedicated?.rxQualSub?.toDouble(), rat = Rat.GSM, band = cell.band,
        )
    }
    val nbiot = diag?.nbiot?.takeIf { carriers.isEmpty() }
    if (nbiot != null) {
        return Sample(
            at = at, cellId = cell.cellId,
            rsrp = cell.rsrp ?: nbiot.rsrp, rsrq = cell.rsrq ?: nbiot.rsrq,
            sinr = cell.sinr ?: nbiot.snr, rssi = cell.rssi ?: nbiot.rssi,
            s1Rsrp = null, s1Sinr = null, s1Rssi = null,
            pusch = nbiot.uplink?.txPower,
            down = nbiot.downlink?.kbps?.div(1000.0),
            up = nbiot.uplink?.kbps?.div(1000.0),
            rbs = nbiot.dci?.dlRepetitions ?: nbiot.uplink?.repetitions,
            mods = null, ulMods = null, ranks = null,
            rat = Rat.LTE, ta = cell.timingAdvance ?: nbiot.timingAdvance, band = bandOf(cell),
        )
    }
    return Sample(
        at = at, cellId = cell.cellId, rsrp = cell.rsrp, rsrq = cell.rsrq, sinr = cell.sinr, rssi = cell.rssi,
        s1Rsrp = second?.rsrp, s1Sinr = second?.sinr, s1Rssi = second?.let { rssiOf(it) },
        pusch = first?.ulPower ?: diag?.totals?.lteTxPower, down = diag?.downMbps, up = diag?.upMbps, rbs = first?.rbs,
        mods = sum(carriers.map { it.mods }), ulMods = sum(carriers.map { it.ulMods }), ranks = first?.ranks,
        nrDown = diag?.takeIf { it.nr.isNotEmpty() }?.nrDownMbps,
        nrUp = diag?.takeIf { it.nr.isNotEmpty() }?.nrUpMbps,
        nrRsrp = leg?.rsrp, nrSinr = leg?.sinr, nrRsrq = leg?.rsrq, nrRssi = leg?.rssi,
        // The leg's uplink: the cell group's PCell carrier, else any carrier that transmitted, else NR's as a whole.
        nrPusch = leg?.let { diag?.nr?.let { nr -> (nr.firstOrNull { it.pcell == true && it.ulPower != null } ?: nr.firstOrNull { it.ulPower != null })?.ulPower } ?: diag?.totals?.nrTxPower },
        rat = cell.rat, ta = cell.timingAdvance.takeIf { cell.rat == Rat.LTE && !cell.advanceUnsure }, band = bandOf(cell), nrBand = leg?.let(::bandOf),
        widthKhz = (first?.takeIf { it.isOf(cell) }?.bandwidthMhz?.let { (it * 1000).roundToInt() } ?: cell.bandwidthKhz).takeIf { cell.rat == Rat.LTE },
        ports = first?.takeIf { cell.rat == Rat.LTE && it.isOf(cell) }?.txAntennas,
        pmis = pmis(diag?.nr.orEmpty()),
        rxDifferences = diag?.let { d -> d.caCarriers.ifEmpty { d.carriers.filter { it.slot == 0 } }.map(::rxDifference).takeIf { list -> list.any { it != null } } },
    )
}
