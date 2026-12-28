package com.efira.app.modem

import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.sameLteCarrier

/**
 * Gives a MIB from Qualcomm's own log ([L3.LTE_MIB_LOG]) the channel number its cell goes by.
 *
 * A MIB carries no channel: the log adds one, and at times it is the same carrier numbered in an overlapping band
 * (66712 in B66 or 2226 in B4 for a cell on 276 in B1, all 2137.6 MHz). The number is taken from the cell's next RRC
 * message, else from what the SIM's readings and messages called that PCI on that carrier. A cell not named elsewhere
 * keeps the logged number: which of the bands it is in can't be told from the MIB.
 */
internal class MibChannels {
    private data class Cell(val sim: Int, val pci: Int)

    /** The channels each PCI was last seen on, the latest last. */
    private val known = object : LinkedHashMap<Cell, List<Int>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Cell, List<Int>>): Boolean = size > MAX_CELLS
    }

    fun onReading(sim: SimRadio) {
        for (cell in sim.cells) if (cell.rat == Rat.LTE) learn(sim.slot + 1, cell.pci ?: continue, cell.arfcn ?: continue)
    }

    /** [logs], in the modem's order, with the MIBs' channels put right. */
    fun named(logs: List<ModemLog>): List<ModemLog> = logs.mapIndexed { index, log ->
        if (log !is L3Message || log.layer != L3Layer.LTE_RRC) return@mapIndexed log
        val pci = log.pci ?: return@mapIndexed log
        val logged = log.arfcn ?: return@mapIndexed log
        if (!isMibLog(log)) {
            learn(log.sim, pci, logged)
            return@mapIndexed log
        }
        val next = (index + 1 until logs.size).firstNotNullOfOrNull { at ->
            (logs[at] as? L3Message)?.takeIf { it.layer == L3Layer.LTE_RRC && !isMibLog(it) && it.sim == log.sim && it.pci == pci }
                ?.arfcn?.takeIf { sameLteCarrier(it, logged) }
        }
        val own = next ?: known[Cell(log.sim, pci)]?.lastOrNull { sameLteCarrier(it, logged) }
        if (own == null || own == logged) log else log.on(own)
    }

    private fun isMibLog(message: L3Message): Boolean = message.asnType == L3.MIB_LOG_TYPE

    private fun learn(sim: Int, pci: Int, arfcn: Int) {
        val cell = Cell(sim, pci)
        val before = known[cell].orEmpty()
        if (before.lastOrNull() != arfcn) known[cell] = (before - arfcn + arfcn).takeLast(MAX_CHANNELS)
    }

    private companion object {
        const val MAX_CELLS = 256
        /** One PCI on several carriers of a site, each a cell of its own. */
        const val MAX_CHANNELS = 8
    }
}
