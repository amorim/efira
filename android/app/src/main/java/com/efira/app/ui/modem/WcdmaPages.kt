package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.AHEAD_MS
import com.efira.app.modem.HISTORY_MS
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Sample
import com.efira.app.modem.SimSessions
import com.efira.app.modem.UmtsCellInfo
import com.efira.app.modem.qc.DiagWcdma
import com.efira.app.modem.qc.WcdmaCellMeas
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.hideId
import java.util.Locale

/**
 * WCDMA pages. RRC fields come from [UmtsCellInfo] (any rooted modem); RACH, dedicated-mode power control and
 * HSPA+ / DC-HSDPA / HSUPA / RLC metrics from [DiagWcdma] (Qualcomm 0x4xxx logs, Shannon 3G items, MediaTek EM).
 */

@Composable
internal fun WcdmaRachPage(sim: ResolvedSim, info: UmtsCellInfo?, under: Boolean = false) {
    PageHeading("WCDMA RACH Analysis", under = under)
    sim.primary?.cell ?: return
    val wcdma = sim.sim.diag?.wcdma
    Card {
        Spacer(Modifier.height(4.dp))
        Facts("Establish Cause", info?.cause?.let(::words), null, null)
        Facts("Preamble Count", wcdma?.rachPreambles?.toString(), "Max Preamble", wcdma?.rachMaxPreambles?.toString())
        Facts("Preamble Offset", wcdma?.rachPowerOffset?.let { "${trim(it.toDouble())} dB" }, "TxPower", wcdma?.rachTxPower?.let(::dbm))
        Facts("Message Length", wcdma?.rachMessageLength?.let { "$it ms" }, "Max TxPower", wcdmaMaxPower(wcdma, info)?.let { dbm(it.toDouble()) })
        Facts("AICH Status", wcdma?.rachAichStatus?.let(::aichName), null, null)
        Spacer(Modifier.height(4.dp))
    }
    if (info?.cause == null && wcdma?.rachPreambles == null && wcdma?.rachTxPower == null) {
        Hint(stringResource(R.string.modem_wcdma_rach_wait))
    }
}

/** Speech quality is a call's commonest frame type (Shannon); MOS and delays are not the modem's measurements. */
@Composable
internal fun WcdmaDedicatedPage(sim: ResolvedSim, info: UmtsCellInfo?) {
    PageHeading("WCDMA Dedicated Mode")
    sim.primary?.cell ?: return
    val diag = sim.sim.diag
    val wcdma = diag?.wcdma
    val spoken = diag?.speech
    // The modem's own state where it reports one, else RRC signalling's.
    val rrc = wcdma?.rrcState ?: info?.rrcState
    // Power control as RRC signalling set it up where it was heard, else as the modem reports it.
    val algorithm = info?.powerControlAlgorithm ?: wcdma?.powerControlAlgorithm
    val tpcStep = if (info?.powerControlAlgorithm != null) info.tpcStepDb else wcdma?.tpcStepDb
    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            Spacer(Modifier.height(4.dp))
            FactCells {
                Cell("RRC State", rrc, 1f)
                Cell("Rx Diversity", null, 1f) { RssiPair(wcdma?.rssiRx, Rat.WCDMA) }
            }
            FactCells {
                Cell("SIR", wcdma?.sir?.let { "${trim(it)} dB" }, 1f)
                Cell("UE TxPower", null, 1f) { LevelBar(Level.TX_POWER, wcdma?.txPower, wcdma?.txPower?.let(::dbm), rat = Rat.WCDMA) }
            }
            FactCells {
                Cell("Power Ctrl Alg.", algorithm?.let { "PCA $it" }, 1f)
                Cell("TxPower Command UL", null, 1f) { Share(wcdma?.tpcUp) }
            }
            FactCells {
                Cell("TPC Step Size", tpcStep?.let { "$it dB" }, 1f)
                Cell("TxPower Command DL", null, 1f) { Share(wcdma?.tpcDown) }
            }
            Facts("Speech Codec DL", spoken?.down?.let(::kbpsNamed), "Speech Codec UL", spoken?.up?.let(::kbpsNamed))
            Facts("Speech Quality DL", wcdma?.speechFrameDown?.let { SPEECH_QUALITY.getOrNull(it) }, "Speech Quality UL", wcdma?.speechFrameUp?.let { SPEECH_QUALITY.getOrNull(it) })
            Spacer(Modifier.height(4.dp))
        }
    }
    if (rrc != "CELL_DCH") Hint(stringResource(R.string.modem_wcdma_dedicated_none))
}

/**
 * HSDPA / DC-HSDPA, HSUPA / EUL and RLC AM data metrics with a live throughput chart; [info] gives the RRC state from
 * signalling where the modem's diagnostics do not.
 */
@Composable
internal fun WcdmaDataPage(sim: ResolvedSim, history: List<Sample>, problem: String?, ahead: List<Sample> = emptyList(), info: UmtsCellInfo? = null) {
    PageHeading("WCDMA Data Metrics")
    val diag = sim.sim.diag
    if (diag == null) {
        Hint(if (problem == null) stringResource(R.string.modem_metrics_wait) else stringResource(R.string.modem_metrics_failed, problem), error = problem != null)
        return
    }
    val wcdma = diag.wcdma
    val hsdpa = wcdma?.hsdpa
    val hsupa = wcdma?.hsupa
    val hasRlc = wcdma?.rlcDownMbps != null || wcdma?.rlcUpMbps != null || wcdma?.rlcDownError != null || wcdma?.rlcUpRetx != null

    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Total("Thput DL", wcdmaDownMbps(wcdma), Modifier.weight(1f))
        Total("Thput UL", wcdmaUpMbps(wcdma), Modifier.weight(1f))
    }

    val enter = fadeIn(tween(200)) + expandVertically(tween(220))
    val exit = fadeOut(tween(150)) + shrinkVertically(tween(180))

    AnimatedVisibility(visible = wcdmaNothingMoves(wcdma, info?.rrcState), enter = enter, exit = exit) {
        Hint(stringResource(R.string.modem_gprs_idle))
    }

    // DC-HSDPA primary vs secondary carrier matrix when dual-carrier is active.
    val showDc = hsdpa != null && (hsdpa.dualCarrier || hsdpa.carriers.size >= 2)
    AnimatedVisibility(visible = showDc, enter = enter, exit = exit) {
        val h = hsdpa ?: return@AnimatedVisibility
        val c0 = h.carriers.firstOrNull { it.index == 0 }
        val c1 = h.carriers.firstOrNull { it.index == 1 }
        val cell0 = wcdma?.cells?.firstOrNull { it.set == 0 }
        val cell1 = wcdmaSecondaryCell(wcdma, info)
        Column {
            Spacer(Modifier.height(8.dp))
            Card {
                TitleChip("DC-HSDPA Carriers", ModemInk.lte)
                MatrixTitles(listOf("Primary (C0)", "Secondary (C1)"))
                MatrixLine("UARFCN / PSC", 2) { col ->
                    val cell = if (col == 0) cell0 else cell1
                    Plain(cell?.let { "${it.uarfcn}/${hideId(it.psc) ?: "–"}" })
                }
                MatrixLine("RSCP / EcNo", 2) { col ->
                    val cell = if (col == 0) cell0 else cell1
                    BarPair(
                        { LevelBar(Level.RSCP, cell?.rscp, cell?.rscp?.let(::level), it, Rat.WCDMA) },
                        { LevelBar(Level.ECN0, cell?.ecio, cell?.ecio?.let(::level), it, Rat.WCDMA) },
                    )
                }
                MatrixLine("MAC Thput", 2) { col -> Plain((if (col == 0) c0 else c1)?.mbps?.let(::wcdmaRate)) }
                MatrixLine("L1 Sched", 2) { col -> Plain((if (col == 0) c0 else c1)?.mbpsScheduled?.let(::wcdmaRate)) }
                MatrixLine("BLER", 2) { col -> ErrorBar((if (col == 0) c0 else c1)?.bler) }
                MatrixLine("CQI", 2) { col -> CqiBar((if (col == 0) c0 else c1)?.cqi) }
                MatrixLine("Codes", 2) { col -> MeanBar((if (col == 0) c0 else c1)?.codes, CODES_TOP) }
                MatrixLine("Modulation", 2) { col -> Plain((if (col == 0) c0 else c1)?.modulation) }
            }
        }
    }

    // HSDPA summary card, unless every row of it would be a dash.
    val hsdpaFacts = hsdpa != null && listOf(hsdpa.mbps, hsdpa.bler, hsdpa.initialBler, hsdpa.cqi, hsdpa.codes, hsdpa.modulation, hsdpa.mods, hsdpa.ack, hsdpa.nack, hsdpa.dtx).any { it != null }
    AnimatedVisibility(visible = hsdpaFacts, enter = enter, exit = exit) {
        val h = hsdpa ?: return@AnimatedVisibility
        val title = buildString {
            append(if (h.dualCarrier) "DC-HSDPA" else "HSDPA")
            h.category?.let { append(" · Cat $it") }
            if (h.qam64) append(" · 64QAM")
        }
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip(title, ModemInk.lte)
                    Facts("MAC Thput", h.mbps?.let(::wcdmaRate), "L1 Sched", h.mbpsScheduled?.let(::wcdmaRate))
                    FactCells {
                        Cell("BLER", null, 1f) { ErrorBar(h.bler) }
                        Cell("iBLER", null, 1f) { ErrorBar(h.initialBler) }
                    }
                    FactCells {
                        Cell("CQI", null, 1f) { CqiBar(h.cqi) }
                        Cell("Codes", null, 1f) { MeanBar(h.codes, CODES_TOP) }
                    }
                    FactCells {
                        Cell("Modulation", h.modulation, 1f)
                        Cell("64Q Util.", null, 1f) { Share(shareNow(h.mods, 2)) }
                        Cell("16Q Util.", null, 1f) { Share(shareNow(h.mods, 1)) }
                        Cell("QPSK Util.", null, 1f) { Share(shareNow(h.mods, 0)) }
                    }
                    if (h.ack != null || h.nack != null || h.dtx != null) {
                        FactCells {
                            Cell("ACK / NACK", null, 1f) { SharePair(h.ack, h.nack) }
                            Cell("DTX", null, 1f) { Share(h.dtx) }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    // HSUPA / EUL card.
    AnimatedVisibility(visible = hsupa != null, enter = enter, exit = exit) {
        val u = hsupa ?: return@AnimatedVisibility
        val title = buildString {
            append("HSUPA / EUL")
            u.ttiMs?.let { append(" · $it ms TTI") }
        }
        val edpdch = listOfNotNull(u.spreadingFactor, u.modulation).joinToString(" ").ifEmpty { null }
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip(title, ModemInk.up)
                    Facts("MAC Thput", u.mbps?.let(::wcdmaRate), "L1 PHY", u.mbpsPhy?.let(::wcdmaRate))
                    FactCells {
                        Cell("ReTX Rate", null, 1f) { ErrorBar(u.retx) }
                        Cell("DTX Rate", null, 1f) { Share(u.dtx) }
                    }
                    FactCells {
                        Cell("Mean E-TFCI", null, 1f) { MeanBar(u.etfci, ETFCI_TOP) }
                        Cell("Serving Grant", null, 1f) { MeanBar(u.servingGrant, GRANT_TOP) }
                    }
                    FactCells {
                        Cell("Happy Bit", null, 1f) { Share(u.happy) }
                        Cell("DPCCH Power", null, 1f) { LevelBar(Level.TX_POWER, u.dpcchPower, u.dpcchPower?.let(::dbm), rat = Rat.WCDMA) }
                    }
                    if (u.ack != null || u.nack != null || edpdch != null) {
                        FactCells {
                            Cell("HICH ACK/NACK", null, 1f) { SharePair(u.ack, u.nack) }
                            Cell("E-DPDCH", edpdch, 1f)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    // RLC AM layer throughput card.
    AnimatedVisibility(visible = hasRlc, enter = enter, exit = exit) {
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                TitleChip("RLC AM Layer", ModemInk.second)
                MatrixTitles(listOf("Downlink", "Uplink"))
                MatrixLine("RLC Thput", 2) { col -> Plain((if (col == 0) wcdma?.rlcDownMbps else wcdma?.rlcUpMbps)?.let(::wcdmaRate)) }
                MatrixLine("RLC Errors", 2) { col -> ErrorBar(if (col == 0) wcdma?.rlcDownError else wcdma?.rlcUpRetx) }
            }
        }
    }

    Spacer(Modifier.height(10.dp))
    val own = ownSpan(history)
    val span = LocalChartSpan.current.span(own)
    val moment = history.lastOrNull()?.at ?: 0L
    val inSight = history.filter { it.at >= moment - span } + ahead.filter { it.at <= moment + AHEAD_MS * span / HISTORY_MS }
    val top = nice(inSight.maxOfOrNull { maxOf(it.down ?: 0.0, it.up ?: 0.0) } ?: 0.0)
    SeriesChart(
        history,
        listOf(
            Series("Thput DL", ChartColors.red, 0.0, top, fillable = true, digits = 2) { it.down },
            Series("Thput UL", ChartColors.blue, 0.0, top, fillable = true, digits = 2) { it.up },
        ),
        left = listOf(wcdmaScale(top), wcdmaScale(top / 2), "0"),
        ahead = ahead,
        spanMs = own,
    )
}

@Composable
private fun SharePair(first: Double?, second: Double?) = BarPair(
    { AmountBar(first, 100.0, first?.let(::wholePct), it) },
    { AmountBar(second, 100.0, second?.let(::wholePct), it) },
)

@Composable
private fun ErrorBar(percent: Double?) = LevelBar(Level.BLER, percent, percent?.let(::pct), rat = Rat.WCDMA)

@Composable
private fun CqiBar(value: Double?) = AmountBar(value, CQI_TOP, value?.let(::trim1), color = CqiAmber)

/** A window's mean with its fraction, over a scale from 0 to [top]. */
@Composable
private fun MeanBar(value: Double?, top: Double) = AmountBar(value, top, value?.let(::trim1))

/** Highest HSDPA CQI (TS 25.214, 6A.2). */
private const val CQI_TOP = 30.0

/** Most HS-PDSCH codes of a cell: SF 16 less the one the common channels take (TS 25.213). */
private const val CODES_TOP = 15.0

/** Highest E-TFCI: seven bits (TS 25.212). */
private const val ETFCI_TOP = 127.0

/** Highest index of the scheduled grant tables (TS 25.321, 9.2.5.2.1.1). */
private const val GRANT_TOP = 37.0

/**
 * DC-HSDPA's secondary cell as the modem names it. What it leaves out comes from RRC signalling's configuration ([info]):
 * the whole cell, or the PSC while both name the same channel.
 */
internal fun wcdmaSecondaryCell(wcdma: DiagWcdma?, info: UmtsCellInfo?): WcdmaCellMeas? {
    val cell = wcdma?.cells?.firstOrNull { it.set == 1 }
    val uarfcn = info?.secondaryUarfcn ?: return cell
    if (cell == null) return WcdmaCellMeas(uarfcn, info.secondaryPsc, null, null, set = 1)
    return if (cell.psc == null && cell.uarfcn == uarfcn) cell.copy(psc = info.secondaryPsc) else cell
}

/** The limit on the random access power: the lower of the cell's and the phone's own. */
internal fun wcdmaMaxPower(wcdma: DiagWcdma?, info: UmtsCellInfo?): Int? = listOfNotNull(info?.maxTxPower, wcdma?.rachMaxTxPower).minOrNull()

/** Downlink throughput: HS-DSCH MAC, else RLC; null when neither was measured. */
internal fun wcdmaDownMbps(wcdma: DiagWcdma?): Double? = wcdma?.hsdpa?.mbps ?: wcdma?.rlcDownMbps

/** Uplink throughput: E-DCH MAC, else RLC; null when neither was measured. */
internal fun wcdmaUpMbps(wcdma: DiagWcdma?): Double? = wcdma?.hsupa?.mbps ?: wcdma?.rlcUpMbps

/**
 * No HSPA or RLC figure while the RRC state (the modem's, else [signalled] from RRC signalling) has no connection that
 * carries data: idle, CELL_PCH, URA_PCH. Without a known state nothing is claimed.
 */
internal fun wcdmaNothingMoves(wcdma: DiagWcdma?, signalled: String? = null): Boolean {
    val measured = wcdma != null && (wcdma.hsdpa != null || wcdma.hsupa != null || wcdma.rlcDownMbps != null ||
        wcdma.rlcDownError != null || wcdma.rlcUpMbps != null || wcdma.rlcUpRetx != null)
    return !measured && (wcdma?.rrcState ?: signalled) in NO_DATA_STATES
}

private val NO_DATA_STATES = setOf("IDLE", "CELL_PCH", "URA_PCH")

/** PDP contexts as their SM messages set them up. */
@Composable
internal fun WcdmaSessionsPage(sessions: SimSessions?) {
    PageHeading("WCDMA UTRA Sessions")
    val contexts = sessions?.pdp.orEmpty()
    if (contexts.isEmpty()) {
        Hint(stringResource(R.string.modem_sessions_none))
        return
    }
    for ((index, context) in contexts.withIndex()) {
        if (index > 0) Spacer(Modifier.height(10.dp))
        Card {
            TitleChip("Session #${index + 1}", ModemInk.second)
            val qos = context.qos
            Facts("Context", "Primary", "NSAPI", context.nsapi?.toString())
            Facts("APN", context.apn, "State", if (context.active) "Active" else "Activating", copies = CopyFirst)
            Facts("MBR DL/UL", pair(qos?.maxDownKbps, qos?.maxUpKbps), "GBR DL/UL", pair(qos?.guaranteedDownKbps, qos?.guaranteedUpKbps))
            // Zero-width spaces let a long IPv6 address wrap after a colon, not inside a group.
            Facts("PDN IP", hideId(context.address?.replace(":", ":\u200B")), null, null, copies = CopyFirst)
            Spacer(Modifier.height(4.dp))
        }
    }
}

/** Down and up bit rates as "2048 / 512 kbps"; null when neither is known. */
private fun pair(down: Int?, up: Int?): String? =
    if (down == null && up == null) null else "${down ?: "–"} / ${up ?: "–"} kbps"

private fun aichName(code: Int): String = when (code) {
    0 -> "No ACK"
    1 -> "Positive ACK"
    2 -> "Negative ACK"
    else -> code.toString()
}

private fun wcdmaRate(mbps: Double): String = if (mbps < 1.0) {
    String.format(Locale.US, "%.0f kbps", mbps * 1000.0)
} else {
    String.format(Locale.US, "%.2f Mbps", mbps)
}

private fun pct(value: Double): String = String.format(Locale.US, "%.1f %%", value)
private fun trim1(value: Double): String = String.format(Locale.US, "%.1f", value)
private fun wcdmaScale(value: Double): String = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')

private fun wholePct(value: Double): String = String.format(Locale.US, "%.0f %%", value)

/** Splits a camelCase value into words: "originatingConversationalCall" to "Originating Conversational Call". */
private fun words(value: String): String =
    value.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace('-', ' ').replaceFirstChar { it.titlecase(Locale.US) }

private fun dbm(value: Double): String = (if (value % 1.0 == 0.0) "${value.toInt()} dBm" else String.format(Locale.US, "%.1f dBm", value)).replace('-', '−')
