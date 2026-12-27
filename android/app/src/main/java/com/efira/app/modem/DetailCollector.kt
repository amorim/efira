package com.efira.app.modem

import com.efira.app.core.CellDetails
import com.efira.app.core.Prevailing
import com.efira.app.modem.log.ModemSession

/**
 * How wide the cells [cells] is certain of are and how many antenna ports they have, as most of the readings of each stay
 * say ([Prevailing]).
 */
class DetailCollector internal constructor(
    private val cells: CellCollector,
    private val samplesUpTo: (slot: Int, at: Long) -> List<Sample>,
    /** An NR cell's CSI-RS ports as RRC set them, for modems that do not tell. */
    private val portsAt: (slot: Int, at: Long, cell: RadioCell) -> Int?,
) {
    constructor(session: ModemSession, cells: CellCollector) : this(cells, session::samplesUpTo, session::csiPortsAt)

    class Told(val cell: RadioCell, val width: Prevailing?, val ports: Prevailing?)

    private val slots = List(CellCollector.SLOTS) { Slot(it) }

    /** What is new by [at], after [CellCollector.upTo] for the same time: soon in a stay, then once a minute and at its end. */
    fun upTo(at: Long): List<Told> = slots.flatMap { it.upTo(at) }

    /** What was not given out yet: at the end of a log. */
    fun rest(): List<Told> = slots.mapNotNull { it.take() }

    private inner class Slot(private val slot: Int) {
        private var stay: CellCollector.Stay? = null
        private var read = 0
        private var width: Prevailing? = null
        private var ports: Prevailing? = null
        private var readings = 0
        private var given = false

        fun upTo(at: Long): List<Told> {
            val samples = samplesUpTo(slot, at)
            val now = cells.on(slot)
            val out = ArrayList<Told>(1)
            if (now !== stay) {
                take()?.let { out += it }
                stay = now
                given = false
                read = samples.size
                while (now != null && read > 0 && samples[read - 1].at >= now.since + SETTLED_MS) read--
            }
            val on = now?.cell ?: return out
            while (read < samples.size) {
                val sample = samples[read++]
                if (sample.cellId != on.cellId || sample.rat != on.rat) continue
                CellDetails.widthOf(sample.widthKhz)?.let { told -> width = width?.with(told) ?: Prevailing(told, 1) }
                val count = sample.ports ?: if (on.rat == Rat.NR) portsAt(slot, sample.at, on) else null
                CellDetails.portsOf(count)?.let { told -> ports = ports?.with(told) ?: Prevailing(told, 1) }
                readings++
            }
            if (readings >= if (given) AGAIN else SOON) take()?.let { out += it }
            return out
        }

        fun take(): Told? {
            val told = stay?.let { Told(it.cell, width, ports) }?.takeIf { width != null || ports != null }
            width = null
            ports = null
            readings = 0
            given = true
            return told
        }
    }

    private companion object {
        /** The first readings of a stay may still have the last cell's figures. */
        const val SETTLED_MS = 2_000L

        /** Readings, about one a second. */
        const val SOON = 8
        const val AGAIN = 60
    }
}
