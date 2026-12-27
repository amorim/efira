package com.efira.app.ui.modem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.qc.slight

/**
 * The rows, columns and pages shown for a SIM whose figures come from a source that has only some of them: a text screen
 * or a few AT answers ([com.efira.app.modem.qc.DiagStats.ratesMeasured] false), or a log with gaps of its own
 * ([com.efira.app.modem.qc.DiagStats.sparse]). Most of a modem's figures are never there, so a row comes with its first value, for any carrier, and stays from then on, through quiet seconds and new
 * cells. Full diagnostics have every row, with dashes for what a window lacks.
 *
 * Kept by the modem screen, one for the live reading and one for each opened log, and asked while composing; only the
 * main thread touches it.
 */
@Stable
internal class ShownRows {
    private val seen = HashSet<String>()

    fun of(sim: ResolvedSim): RowsOf = if (sim.sim.diag?.whole == false) RowsOf(seen, sim.sim.slot) else ALL

    /**
     * The pages [sim]'s source, one without root, has nothing for: LTE MIMO without levels per antenna, Spatial without a
     * rank or a transmission mode, Dedicated Mode without a transmit power or 2G's channel; the call's page without a call, which unlike the rest goes again. [awaited]: its
     * figures are still to come from such a source. Random access has its page where the source reads any, which the caller knows.
     */
    fun missing(sim: ResolvedSim, awaited: Boolean): Set<ModemPage> {
        val diag = sim.sim.diag
        if (if (diag == null || diag.slight) !awaited else diag.whole) return setOfNotNull(ModemPage.DEDICATED, ModemPage.RACH.takeIf { diag?.ratesMeasured != false || !diag.talking })
        // By source, not by SIM: what one SIM's screens have, the other's will, and its pages are there from the start.
        val rows = RowsOf(seen, ANY_SIM)
        val lte = diag?.carriers.orEmpty()
        return setOfNotNull(
            ModemPage.RACH.takeIf { diag?.talking != true },
            ModemPage.DEDICATED.takeUnless { rows.shows("dedicated", diag?.gsm?.dedicated != null || lte.any { it.ulPucch != null } || diag?.nr.orEmpty().any { it.ulPucch != null }) },
            ModemPage.MIMO.takeUnless { rows.shows("antennas", lte.any { it.rsrpRx != null || it.sinrRx != null }) },
            ModemPage.SPATIAL.takeUnless { rows.shows("spatial", lte.any { it.rank != null || it.transmissionMode != null }) },
        )
    }

    /** Every figure a modem has may come from the source. */
    private val com.efira.app.modem.qc.DiagStats.whole: Boolean get() = ratesMeasured && !sparse

    /** A call is on: its codec is named, or its packets are counted. */
    private val com.efira.app.modem.qc.DiagStats.talking: Boolean get() = speech != null || rtpDown != null || rtpUp != null

    private companion object {
        const val ANY_SIM = -1
        val ALL = RowsOf(null, 0)
    }
}

/** [ShownRows] of one SIM; [seen] null: every row. */
internal class RowsOf(private val seen: MutableSet<String>?, private val slot: Int) {
    /** Every row shows: full diagnostics. */
    val all: Boolean get() = seen == null

    /** Whether [row] shows, given that it has a value now ([known]). */
    fun shows(row: String, known: Boolean): Boolean {
        val rows = seen ?: return true
        if (known) rows += "$slot $row"
        return known || "$slot $row" in rows
    }
}

/** [content], the row [row] of [rows], from its first value on: at once, as everything a reading brings to a live table. */
@Composable
internal fun Shown(rows: RowsOf, row: String, known: Boolean, content: @Composable () -> Unit) {
    if (rows.shows(row, known)) content()
}

internal val LocalShownRows = staticCompositionLocalOf { ShownRows() }
