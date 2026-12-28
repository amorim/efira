package com.efira.app.ui.modem

import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SourceKind
import com.efira.app.modem.log.GoneSims
import com.efira.app.modem.log.ServedSim

/**
 * What the live readings gave last: each SIM's last reading with a serving cell, and the SIMs and the source of the last
 * reading that had a SIM. A modem that restarts takes its SIMs along for some seconds, and its helper for longer; the
 * pages go on from these.
 */
internal class LastReadings {
    private val served = HashMap<Int, ServedSim>()
    private var read: List<ResolvedSim> = emptyList()

    /** The last reading that had a SIM; null before one. */
    var gone: GoneSims? = null
        private set

    /** A reading of [sims] made at [at], [shown] as the page has it; one without a SIM changes nothing. */
    fun take(sims: List<ResolvedSim>, source: SourceKind?, at: Long, shown: ResolvedSim? = null) {
        if (sims.isEmpty() || sims === read) return
        read = sims
        gone = GoneSims(sims, source)
        for (sim in sims) if (sim.primary != null) served[sim.sim.slot] = ServedSim(shown?.takeIf { it.sim.slot == sim.sim.slot } ?: sim, at, source)
    }

    /** The last reading of the SIM in [slot] that had a serving cell. */
    fun served(slot: Int): ServedSim? = served[slot]
}
