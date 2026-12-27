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
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.qc.CdmaPilot
import com.efira.app.modem.qc.cdmaBandFrequency
import com.efira.app.modem.qc.cdmaDownlinkMhz
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.hideId
import java.util.Locale

/**
 * CDMA (1xRTT) and 1xEV (HDR) data and dedicated-mode pages.
 */

private val legacyEnter = fadeIn(tween(200)) + expandVertically(tween(220))
private val legacyExit = fadeOut(tween(150)) + shrinkVertically(tween(180))

@Composable
internal fun CdmaDataPage(sim: ResolvedSim, problem: String?) {
    PageHeading("1xRTT Data")
    val cell = sim.primary?.cell
    val cdma = sim.sim.diag?.cdma
    if (cell == null && cdma == null) {
        Hint(problem?.let { stringResource(R.string.modem_metrics_failed, it) } ?: stringResource(R.string.modem_metrics_wait), error = problem != null)
        return
    }
    val band = cdma?.band ?: cell?.band
    val ch = cdma?.channel ?: cell?.arfcn
    val freq = if (band != null && ch != null) cdmaDownlinkMhz(band, ch) else null
    val rssi = cdma?.rssi ?: cell?.rssi
    val ecio = cdma?.ecio ?: cell?.rsrq

    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            TitleChip("CDMA Radio Link", ModemInk.lte)
            Facts("Band Class", band?.let { b -> listOfNotNull("BC$b", cdmaBandFrequency(b)).joinToString(" · ") }, "Channel / Freq", ch?.let { c -> freq?.let { "$c / ${legacyMhz(it)}" } ?: c.toString() })
            Facts("Serving PN", (cdma?.pn ?: cell?.pci)?.let { hideId(it) }, "Searcher State", cdma?.state, copies = CopyFirst)
            FactCells {
                Cell("RSSI", null, 1f) { RssiLevel(rssi) }
                Cell("Ec/Io", null, 1f) { EcioLevel(ecio) }
            }
            FactCells {
                Cell("UE TxPower", null, 1f) { TxLevel(cdma?.txPower) }
                Cell("Forward FER", null, 1f) { ErrorLevel(cdma?.fer) }
            }
            FactCells {
                Cell("Rx Diversity", null, 1f) { RssiPair(cdma?.rssiRx, Rat.CDMA) }
                Cell("Radio Config", cdma?.radioConfig?.let { "RC$it" }, 1f)
            }
            Facts("SID / NID", listOfNotNull(cell?.let(::sidOf), cell?.tac?.toString()).takeIf { it.isNotEmpty() }?.joinToString(" / "), "Base ID", cell?.cellId?.let { hideId(it) }, copies = CopySecond)
            Spacer(Modifier.height(4.dp))
        }
    }

    PilotSetsCard("CDMA Pilot Sets", cdma?.pilots.orEmpty())
}

@Composable
internal fun CdmaDedicatedPage(sim: ResolvedSim) {
    PageHeading("CDMA Dedicated Mode")
    val cdma = sim.sim.diag?.cdma
    val cell = sim.primary?.cell
    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            Spacer(Modifier.height(4.dp))
            Facts("State", cdma?.state, "Radio Config", cdma?.radioConfig?.let { "RC$it" })
            FactCells {
                Cell("UE TxPower", null, 1f) { TxLevel(cdma?.txPower) }
                Cell("Forward FER", null, 1f) { ErrorLevel(cdma?.fer) }
            }
            FactCells {
                Cell("RSSI", null, 1f) { RssiLevel(cdma?.rssi ?: cell?.rssi) }
                Cell("Ec/Io", null, 1f) { EcioLevel(cdma?.ecio ?: cell?.rsrq) }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
    if (cdma == null) Hint(stringResource(R.string.modem_cdma_wait))
}

@Composable
internal fun EvdoDataPage(sim: ResolvedSim, problem: String?) {
    PageHeading("1xEV Data")
    val cell = sim.primary?.cell
    val evdo = sim.sim.diag?.evdo
    if (cell == null && evdo == null) {
        Hint(problem?.let { stringResource(R.string.modem_metrics_failed, it) } ?: stringResource(R.string.modem_metrics_wait), error = problem != null)
        return
    }
    val band = evdo?.band ?: cell?.band
    val ch = evdo?.channel ?: cell?.arfcn
    val freq = if (band != null && ch != null) cdmaDownlinkMhz(band, ch) else null
    val rssi = evdo?.rssi ?: cell?.rssi
    val ecio = evdo?.ecio ?: cell?.rsrq
    val sinr = evdo?.sinr ?: cell?.sinr

    AnimatedVisibility(visible = evdo?.dlKbps != null, enter = legacyEnter, exit = legacyExit) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Total("DRC Rate", evdo?.dlKbps?.div(1000.0), Modifier.weight(1f))
            Spacer(Modifier.weight(1f))
        }
    }

    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            TitleChip("1xEV Air Link", ModemInk.nr)
            Facts("AT State", evdo?.state, "Session State", evdo?.sessionState)
            Facts("Band Class", band?.let { b -> listOfNotNull("BC$b", cdmaBandFrequency(b)).joinToString(" · ") }, "Channel / Freq", ch?.let { c -> freq?.let { "$c / ${legacyMhz(it)}" } ?: c.toString() })
            Facts("Serving PN", (evdo?.pn ?: cell?.pci)?.let { hideId(it) }, "Color Code", evdo?.colorCode?.toString(), copies = CopyFirst)
            FactCells {
                Cell("DRC Index", evdo?.drc?.let { d -> evdo.dlKbps?.let { "DRC $d (${legacyKbps(it)})" } ?: "DRC $d" }, 1f)
                Cell("PER", null, 1f) { ErrorLevel(evdo?.per) }
            }
            FactCells {
                Cell("RSSI / Io", null, 1f) { RssiLevel(rssi) }
                Cell("Ec/Io", null, 1f) { EcioLevel(ecio) }
            }
            FactCells {
                Cell("SINR", null, 1f) { SinrLevel(sinr) }
                Cell("Rx Diversity", null, 1f) { RssiPair(evdo?.rssiRx, Rat.EVDO) }
            }
            Spacer(Modifier.height(4.dp))
        }
    }

    AnimatedVisibility(
        visible = evdo?.txPower != null || evdo?.txPilotPower != null || evdo?.txOpenLoop != null,
        enter = legacyEnter, exit = legacyExit,
    ) {
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip("1xEV Power Control", ModemInk.up)
                    FactCells {
                        Cell("TX Total", null, 1f) { TxLevel(evdo?.txPower) }
                        Cell("TX Pilot", null, 1f) { TxLevel(evdo?.txPilotPower) }
                    }
                    FactCells {
                        Cell("TX Open Loop", null, 1f) { TxLevel(evdo?.txOpenLoop) }
                        Cell("TX Closed Adj", evdo?.txClosedLoop?.let(::legacyDb), 1f)
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    PilotSetsCard("1xEV Pilot Sets", evdo?.pilots.orEmpty())
}

@Composable
internal fun EvdoDedicatedPage(sim: ResolvedSim) {
    PageHeading("1xEV Dedicated Mode")
    val evdo = sim.sim.diag?.evdo
    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            Spacer(Modifier.height(4.dp))
            Facts("AT State", evdo?.state, "Session State", evdo?.sessionState)
            Facts("Hybrid Mode", evdo?.hybrid?.let { if (it) "On" else "Off" }, "DRC", evdo?.drc?.toString())
            FactCells {
                Cell("TX Total", null, 1f) { TxLevel(evdo?.txPower) }
                Cell("TX Pilot", null, 1f) { TxLevel(evdo?.txPilotPower) }
            }
            FactCells {
                Cell("PER", null, 1f) { ErrorLevel(evdo?.per) }
                Cell("SINR", null, 1f) { SinrLevel(evdo?.sinr) }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
    if (evdo == null) Hint(stringResource(R.string.modem_cdma_wait))
}

@Composable
private fun PilotSetsCard(title: String, pilots: List<CdmaPilot>) {
    AnimatedVisibility(visible = pilots.isNotEmpty(), enter = legacyEnter, exit = legacyExit) {
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip(title, ModemInk.second)
                    for (p in pilots.sortedWith(compareBy<CdmaPilot> { it.set }.thenByDescending { it.ecio ?: -999.0 })) {
                        val tag = when (p.set) {
                            0 -> "Active"
                            1 -> "Cand"
                            else -> "Nbr"
                        }
                        val chan = listOfNotNull(p.band?.let { "BC$it" }, p.channel?.toString()).joinToString(" / ").ifEmpty { null }
                        FactCells {
                            Cell("$tag · PN ${hideId(p.pn)}", null, 1f) { EcioLevel(p.ecio) }
                            Cell("Ch", chan, 1f)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }
}

/**
 * The cell's SID. Every source puts the SID in the MNC's place exactly when it has no network code (MCC); with one,
 * the MNC is the network's and the SID is not known.
 */
internal fun sidOf(cell: RadioCell): String? = cell.mnc.takeIf { cell.mcc == null }

/* 1x and EV-DO share their legends, so one [Rat] serves both. */

@Composable
private fun RssiLevel(dbm: Double?) = LevelBar(Level.RSSI, dbm, dbm?.let(::legacyDbm), rat = Rat.CDMA)

@Composable
private fun EcioLevel(db: Double?) = LevelBar(Level.ECN0, db, db?.let(::legacyDb), rat = Rat.CDMA)

@Composable
private fun SinrLevel(db: Double?) = LevelBar(Level.SINR, db, db?.let(::legacyDb), rat = Rat.CDMA)

@Composable
private fun TxLevel(dbm: Double?) = LevelBar(Level.TX_POWER, dbm, dbm?.let(::legacyDbm), rat = Rat.CDMA)

@Composable
private fun ErrorLevel(percent: Double?) = LevelBar(Level.BLER, percent, percent?.let(::legacyPct), rat = Rat.CDMA)

private fun legacyDbm(v: Double): String = String.format(Locale.US, "%.1f dBm", v).replace('-', '−')
private fun legacyDb(v: Double): String = String.format(Locale.US, "%.1f dB", v).replace('-', '−')
private fun legacyPct(v: Double): String = String.format(Locale.US, "%.1f %%", v)
private fun legacyMhz(v: Double): String = String.format(Locale.US, "%.1f MHz", v)
private fun legacyKbps(v: Double): String = if (v >= 1000.0) String.format(Locale.US, "%.2f Mbps", v / 1000.0) else String.format(Locale.US, "%.1f kbps", v)
