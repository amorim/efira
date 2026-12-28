package com.efira.app.modem

import com.efira.app.core.Operator
import com.efira.app.core.TaStep
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.satelliteBandForEarfcn
import com.efira.app.modem.qc.soleNrBand

/**
 * Modem readings in one shape regardless of source: Android's telephony (no root), Qualcomm over QMI and DIAG (root),
 * Shannon (Samsung Exynos) over its diagnostic monitor (root), or a script of synthetic readings (debug builds). Null
 * fields are unknown to the source.
 */
enum class Rat(val label: String) {
    GSM("GSM"), WCDMA("UMTS"), LTE("LTE"), NR("NR"), CDMA("CDMA"), EVDO("1xEV"),
}

/** Serving cell, an aggregated carrier (SCell, or the NR leg on an LTE anchor), or a neighbour. */
enum class CellRole { PRIMARY, SECONDARY, NEIGHBOUR }

data class RadioCell @JvmOverloads constructor(
    val rat: Rat,
    val role: CellRole,
    val mcc: String? = null,
    val mnc: String? = null,
    val tac: Int? = null,
    /** ECI (LTE, 28 bits), NCI (NR, 36 bits), CID (UMTS, GSM). */
    val cellId: Long? = null,
    /** PCI (LTE, NR), PSC (UMTS), BSIC (GSM). */
    val pci: Int? = null,
    /** The downlink channel: EARFCN, NR-ARFCN, UARFCN, ARFCN. */
    val arfcn: Int? = null,
    val band: Int? = null,
    val bandwidthKhz: Int? = null,
    /** dBm: RSRP (LTE), SS-RSRP (NR), RSCP (UMTS). */
    val rsrp: Double? = null,
    /** dB. */
    val rsrq: Double? = null,
    /** dBm. */
    val rssi: Double? = null,
    /** dB: SNR (LTE), SS-SINR (NR). */
    val sinr: Double? = null,
    val cqi: Int? = null,
    /** In the modem's units: for LTE, steps of 16 Ts (78.12 m one way); Android's unit is longer on some phones. */
    val timingAdvance: Int? = null,
    /** NR: index of the SSB beam the modem measured the cell on. */
    val beam: Int? = null,
    /**
     * NR: CSI-RS levels (dBm, dB, dB) where Android reports them beside or instead of SS levels (no root; some modems
     * report only these in NSA).
     */
    val csiRsrp: Double? = null,
    val csiRsrq: Double? = null,
    val csiSinr: Double? = null,
    /**
     * NR: timing advance as Android reports it (no root). By Android's definition microseconds one way
     * (CellSignalStrengthNr.getTimingAdvanceMicros), but phones fill it otherwise: Dimensity modems pass on the
     * network's steps (95 beside the modem's own 95), so on MediaTek it is shown as steps, and an Exynos 5400 gave 31 on
     * a cell where its modem had 7 steps. No distance is taken from it. Not [timingAdvance], the modem's own, in steps ([nrTaMetres]).
     */
    val timingAdvanceUs: Int? = null,
    /**
     * True if [sinr] comes from Android's SignalStrength report (no root), not the cell's own measurement. Android
     * passes the report on only when the signal level changes, so it lags (X52: 7 dB reported while the modem measured
     * 4–8).
     */
    val sinrReported: Boolean = false,
    /**
     * The networks an LTE or NR cell shared by several lists, "262-01,262-02", the base station's own first
     * ([CellNetworks]); null for a cell of one network and one whose list was not read. [mcc] and [mnc] are the SIM's.
     */
    val networks: String? = null,
    /** [timingAdvance] may hold more than the distance, so none is taken from it ([com.efira.app.modem.qc.TddAdvance]). */
    val advanceUnsure: Boolean = false,
) {
    /** LTE eNB ID (the ECI without its last 8 bits). */
    val enb: Int? get() = if (rat == Rat.LTE) cellId?.let { (it shr 8).toInt() } else null

    /** LTE cell ID within its eNB (the ECI's last 8 bits). */
    val localCell: Int? get() = if (rat == Rat.LTE) cellId?.let { (it and 0xFF).toInt() } else null

    /** The cell's operator from its PLMN; null if the cell gives none (most neighbours). */
    val operator: Operator? get() = operatorOf(mcc, mnc)

    /** Distance from the timing advance, metres (LTE only), at [stepM] one way per unit ([taStepM]). */
    fun timingAdvanceMetres(stepM: Double): Double? = if (rat == Rat.LTE && !advanceUnsure) timingAdvance?.let { it * stepM } else null

    /**
     * Band label ("B3", "n78", "BC0"): the modem's band, else the band holding the channel, as for neighbours that
     * come without one. An EARFCN lies in one band; an NR-ARFCN several bands hold (n77/n78) gives none ([soleNrBand]).
     */
    val bandName: String? get() = (band ?: channelBand)?.let {
        when (rat) {
            Rat.NR -> "n$it"
            Rat.CDMA, Rat.EVDO -> "BC$it"
            else -> "B$it"
        }
    }

    /**
     * Whether [other] is on the same carrier with the same PCI. An NB-IoT cell known by its identity alone may tell its
     * channel later: that is the same cell.
     */
    fun sameRadio(other: RadioCell): Boolean = rat == other.rat && pci == other.pci &&
        (arfcn == other.arfcn || rat == Rat.LTE && pci == null && (arfcn == null || other.arfcn == null) && cellId != null && cellId == other.cellId)

    private val channelBand: Int? get() = arfcn?.let {
        when (rat) {
            Rat.LTE -> lteBandForEarfcn(it) ?: satelliteBandForEarfcn(it)
            Rat.NR -> soleNrBand(it.toLong())
            else -> null
        }
    }

    companion object {
        const val LTE_TA_STEP_M = 78.12
    }
}

/** The SIM's network mode as far as the source can tell (CA and NSA are guesses without root). */
enum class NetworkMode(val label: String) {
    NONE("—"), GSM("2G"), WCDMA("3G"), LTE("LTE"), LTE_CA("LTE-A"), NR_NSA("5G NSA"), NR_SA("5G SA"),
    CDMA("CDMA"), EVDO("1xEV"),
}

/** One SIM's radio state. */
data class SimRadio @JvmOverloads constructor(
    val subscriptionId: Int,
    /** SIM slot (0-based); -1 if unknown. */
    val slot: Int,
    /** The SIM's operator name as the phone reports it. */
    val carrier: String,
    val mode: NetworkMode,
    val cells: List<RadioCell>,
    /** The modem's per-carrier diagnostics for the last second (root); null without them. */
    val diag: com.efira.app.modem.qc.DiagStats? = null,
    /** Camped without registration: limited service, emergency calls only (root: reported by the modem). */
    val limited: Boolean = false,
    /**
     * GSM: also GPRS-attached, so the technology is GPRS or EDGE depending on the cell; false for voice only. Null on
     * other technologies or if unknown.
     */
    val packet: Boolean? = null,
    /** GSM: the cell supports EDGE (EGPRS); false for plain GPRS; null if unknown. */
    val egprs: Boolean? = null,
    /**
     * Number of carriers Android reports (ServiceState bandwidths, one per LTE carrier plus NR in NSA). Set only while
     * connected, since an idle SIM keeps its last connection's, and only for sources without better carrier info
     * (Android's readings alone). Null if not reported.
     */
    val carriers: Int? = null,
) {
    val primary: RadioCell? get() = cells.firstOrNull { it.role == CellRole.PRIMARY }
    val secondary: List<RadioCell> get() = cells.filter { it.role == CellRole.SECONDARY }
    val neighbours: List<RadioCell> get() = cells.filter { it.role == CellRole.NEIGHBOUR }
}

enum class SourceKind {
    ANDROID, QUALCOMM, SCRIPT, SHANNON,

    /**
     * MediaTek with root: Android's cells plus the modem's own measurements, signalling and random access (Helio via
     * MediaTek's md_monitor); forcing via AT commands.
     */
    MEDIATEK,

    /**
     * Android's telephony without root, plus what it gives the shell user via Shizuku: aggregated carriers, data
     * connections, and the radio interface's log for events.
     */
    SHIZUKU,

    /**
     * UNISOC / Spreadtrum with root: the modem's log and what telephony tells the shell user, as [SHIZUKU] has them; without a
     * log Android's cells plus the modem's engineering measurements (`AT+SPENGMD`). LTE and NR bands are locked by the
     * modem's own command, the rest goes through Android's radio interface.
     */
    UNISOC,

    /**
     * Values another recorder decoded, from a .trp without the modem's own packets, with the layer-3 messages it kept
     * whole ([com.efira.app.modem.log.RecordedReading]). Of logs only.
     */
    RECORDED;

    /** The modem's own measurements and signalling are available: a root source, or a recorder's ([RECORDED]). */
    val rooted: Boolean get() = this == QUALCOMM || this == SHANNON || this == MEDIATEK || this == UNISOC || this == RECORDED

    /** Forcing (band, RAT and cell locks) works on every root source of the phone itself. */
    val forcible: Boolean get() = rooted && this != RECORDED
}

/**
 * The source whose pages this one's readings are shown on: root reads a UNISOC modem the shell user's way, so they hold what
 * has come, as without root.
 */
val SourceKind?.shownAs: SourceKind? get() = if (this == SourceKind.UNISOC) SourceKind.SHIZUKU else this

/** Metres per LTE timing advance unit in this source's readings: [chosen] without root, else the modem's 16 Ts. */
fun SourceKind?.taStepM(chosen: TaStep): Double = if (this?.rooted == true) RadioCell.LTE_TA_STEP_M else chosen.metres

/**
 * Metres one way for [ta] steps of an NR timing advance: a step is 16·64·Tc / 2^µ (TS 38.213 4.2), LTE's at 15 kHz and
 * half as long with each doubling of the subcarrier spacing. Null for an unknown spacing.
 */
fun nrTaMetres(ta: Int, scsKhz: Int?): Double? {
    val shorter = when (scsKhz) { 15 -> 1; 30 -> 2; 60 -> 4; 120 -> 8; else -> return null }
    return ta * RadioCell.LTE_TA_STEP_M / shorter
}

/** One reading of all SIMs. */
data class RadioSnapshot(
    val source: SourceKind,
    /** When it was taken, System.currentTimeMillis(). */
    val takenAt: Long,
    val sims: List<SimRadio>,
)

/** Why a source has no readings. */
enum class Blocked {
    /** Location and phone state permissions are not granted yet. */
    PERMISSION,

    /** Location is off: Android then hides all cells. */
    LOCATION_OFF,

    /** No modem, or no SIM in it. */
    NO_SIM,
}

sealed interface Reading {
    /**
     * [raw] / [sdm]: the modem's undecoded answers where available (root), kept in the log. [stats]: MediaTek
     * statistics per slot as DiagStats JSON, also logged beside the cells.
     */
    data class Cells @JvmOverloads constructor(
        val snapshot: RadioSnapshot,
        val raw: com.efira.app.modem.qc.QcRaw? = null,
        val sdm: com.efira.app.modem.sec.SdmRaw? = null,
        val stats: Map<Int, String> = emptyMap(),
        /**
         * Readings of the moments before this one that the source could make only now, oldest first: a log that comes in
         * batches. They go into the session, not onto the screen.
         */
        val past: List<Cells> = emptyList(),
        /** The modem's figures in it are of an earlier moment, at which the session has them already: shown, not kept. */
        val held: Boolean = false,
    ) : Reading
    data class Stopped(val reason: Blocked) : Reading
}

/** NR-ARFCN frequency, MHz (TS 38.104 global raster). */
fun nrArfcnMhz(arfcn: Int): Double = when {
    arfcn < 600_000 -> arfcn * 0.005
    arfcn < 2_016_667 -> 3000 + (arfcn - 600_000) * 0.015
    else -> 24250.08 + (arfcn - 2_016_667) * 0.06
}

/**
 * Sync raster number (GSCN) of an SSB at [ssbArfcn] (TS 38.101-1 and 38.101-2, table 5.4.3.1-1); null if the SSB is
 * off the raster (an SCell's may be).
 */
fun nrGscn(ssbArfcn: Int): Int? {
    val khz = Math.round(nrArfcnMhz(ssbArfcn) * 1000)
    return when {
        khz < 3_000_000 -> {
            val n = khz / 1200
            when (khz - n * 1200) {
                50L -> 3 * n.toInt() - 1
                150L -> 3 * n.toInt()
                250L -> 3 * n.toInt() + 1
                else -> null
            }
        }
        khz < 24_250_000 -> ((khz - 3_000_000) / 1440).takeIf { (khz - 3_000_000) % 1440 == 0L }?.let { 7499 + it.toInt() }
        else -> ((khz - 24_250_080) / 17_280).takeIf { (khz - 24_250_080) % 17_280 == 0L }?.let { 22256 + it.toInt() }
    }
}

/** Ukraine's three operators by PLMN. */
fun operatorOf(mcc: String?, mnc: String?): Operator? {
    if (mcc != "255") return null
    return when (mnc?.toIntOrNull()) {
        1 -> Operator.VODAFONE
        3 -> Operator.KYIVSTAR
        6 -> Operator.LIFECELL
        else -> null
    }
}
