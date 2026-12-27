package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind

/**
 * Gives a Qualcomm reading's LTE primary cell its channel and PCI while the modem names the cell by its identity only.
 * Losing LTE, and in some changes of cell, the modem refuses the cell location and leaves the CA info's PCell unfilled
 * ([NasAggregation]), but still says it is in service on that cell ID: for one reading, or for 8 s and more. A cell ID
 * has one channel and PCI, so those of the last reading with the same ID are the cell's; with another ID they stay
 * unknown.
 *
 * Works in the readings' order, live and in replay alike (com.efira.app.modem.log.ModemSession); the log keeps the
 * modem's replies as they came.
 */
class LastRadio {
    /** Where a cell was: what a reading without a channel lacks. */
    data class Radio(val arfcn: Int, val pci: Int, val band: Int?, val bandwidthKhz: Int?)

    /** A cell ID and its radio; null once readings with this ID disagreed. */
    private class Seen(val cellId: Long, val radio: Radio?)

    /** By slot. */
    private val seen = HashMap<Int, Seen>()

    /** The radios of [reading]'s primary cells (the next in order) that came without one, by slot. */
    fun of(reading: Reading.Cells): Map<Int, Radio> {
        if (reading.snapshot.source != SourceKind.QUALCOMM) return emptyMap()
        var out: HashMap<Int, Radio>? = null
        for (sim in reading.snapshot.sims) {
            val cell = sim.primary?.takeIf { it.rat == Rat.LTE } ?: continue
            val id = cell.cellId ?: continue
            val last = seen[sim.slot]?.takeIf { it.cellId == id }
            if (cell.isBare()) {
                last?.radio?.let { out = (out ?: HashMap(2)).apply { put(sim.slot, it) } }
                continue
            }
            val radio = Radio(cell.arfcn ?: continue, cell.pci ?: continue, cell.band, cell.bandwidthKhz)
            // Past a handover the last cell's identity can come with the new PCI: neither is taken then.
            val agrees = last?.radio == null || last.radio.arfcn == radio.arfcn && last.radio.pci == radio.pci
            seen[sim.slot] = Seen(id, radio.takeIf { agrees })
        }
        return out.orEmpty()
    }

    companion object {
        private fun RadioCell.isBare() = arfcn == null && pci == null

        /** [reading] with [radios] for the primary cells of their slots. */
        fun with(reading: Reading.Cells, radios: Map<Int, Radio>): Reading.Cells {
            if (radios.isEmpty()) return reading
            val sims = reading.snapshot.sims.map { sim ->
                val radio = radios[sim.slot] ?: return@map sim
                sim.copy(
                    cells = sim.cells.map {
                        if (it.role != CellRole.PRIMARY || !it.isBare()) it
                        else it.copy(arfcn = radio.arfcn, pci = radio.pci, band = radio.band ?: it.band, bandwidthKhz = radio.bandwidthKhz ?: it.bandwidthKhz)
                    },
                )
            }
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims))
        }
    }
}
