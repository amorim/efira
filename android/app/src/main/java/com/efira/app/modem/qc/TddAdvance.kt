package com.efira.app.modem.qc

import com.efira.app.modem.RachAccess
import com.efira.app.modem.RachResult
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind

/**
 * Settles whether a Qualcomm modem's own LTE timing advance on a TDD cell includes the fixed part of the uplink's lead.
 * On TDD the phone sends (N_TA + 624)·Ts ahead, on FDD N_TA·Ts (TS 36.211 8.1); the distance is in N_TA alone, and 624 Ts
 * are 39 steps, 3 km. The random access response carries N_TA alone (TS 36.213 4.2.3), so the readings right after an
 * access on the same cell tell: equal, or 39 more.
 *
 * Works in the readings' order, live and in replay alike (com.efira.app.modem.log.ModemSession); the log keeps the
 * modem's replies as they came. Guarded by the session's lock. [known]: the balance from before, which [keep] is given
 * as it changes.
 */
class TddAdvance(known: Int = 0, private val keep: (Int) -> Unit = {}) {
    /** Accesses that found the part included less those that did not, within ±[MOST]; 0: not known. */
    var balance: Int = known.coerceIn(-MOST, MOST)
        private set

    /** A SIM's serving cell, since its first reading there, and the last access compared on it. */
    private class Stay(val arfcn: Int?, val pci: Int?, val since: Long, var compared: Long = Long.MIN_VALUE)

    /** By slot. */
    private val stays = HashMap<Int, Stay>()

    /** Takes the next reading, as the modem gave it, with each SIM's random accesses known by then. Returns [balance]. */
    fun on(reading: Reading.Cells, accesses: (slot: Int) -> List<RachAccess>): Int {
        if (reading.snapshot.source != SourceKind.QUALCOMM) return balance
        val at = reading.snapshot.takenAt
        for (sim in reading.snapshot.sims) {
            val cell = sim.primary
            if (cell == null || cell.rat != Rat.LTE) {
                stays.remove(sim.slot)
                continue
            }
            val stay = stays[sim.slot]?.takeIf { it.arfcn == cell.arfcn && it.pci == cell.pci } ?: Stay(cell.arfcn, cell.pci, at).also { stays[sim.slot] = it }
            if (!sim.isTold(cell)) continue
            // The records don't name their cell: only an access between two readings of one cell is surely its own.
            val access = accesses(sim.slot).lastOrNull { it.nr == null } ?: continue
            if (access.at < stay.since || access.at == stay.compared || at - access.at !in SETTLED_MS..FRESH_MS) continue
            val answered = access.last?.takeIf { !it.nbiot && (it.result == null || it.result == RachResult.SUCCESS) } ?: continue
            val more = cell.timingAdvance!! - (answered.timingAdvance ?: continue)
            val vote = when (more) {
                in -NEAR..NEAR -> -1
                in PART - NEAR..PART + NEAR -> 1
                else -> continue
            }
            stay.compared = access.at
            val next = (balance + vote).coerceIn(-MOST, MOST)
            if (next != balance) keep(next)
            balance = next
        }
        return balance
    }

    companion object {
        /** 624 Ts in steps of 16. */
        private const val PART = 39

        /** The least reading with the part in it: the modem gives whole µs, and 20 of the 20.3 are 38 steps. */
        private const val LEAST = 38

        /** Whole µs are 2 steps, and the phone may have moved since the response. */
        private const val NEAR = 3

        private const val MOST = 3

        /** When after an access's first record a reading has its advance, and until when it is still about the same. */
        private const val SETTLED_MS = 1_000L
        private const val FRESH_MS = 6_000L

        /** Whether [cell], the SIM's primary, is on TDD with an advance of QMI's: NB-IoT's comes from the response itself. */
        private fun SimRadio.isTold(cell: RadioCell): Boolean =
            cell.rat == Rat.LTE && cell.timingAdvance != null && cell.arfcn?.let(::isLteTdd) == true && diag?.nbiot?.timingAdvance == null

        /**
         * [reading], as the modem gave it, with its TDD cells' advances as distances: without the fixed part where the
         * modem includes it ([balance] above 0). While that is not known, one that may hold it is marked
         * ([RadioCell.advanceUnsure]).
         */
        fun with(reading: Reading.Cells, balance: Int): Reading.Cells {
            if (reading.snapshot.source != SourceKind.QUALCOMM || balance < 0) return reading
            if (reading.snapshot.sims.none { sim -> sim.primary?.let { sim.isTold(it) } == true }) return reading
            val sims = reading.snapshot.sims.map { sim ->
                val primary = sim.primary?.takeIf { sim.isTold(it) } ?: return@map sim
                val told = primary.timingAdvance!!
                val changed = when {
                    balance == 0 -> if (told < LEAST) return@map sim else primary.copy(advanceUnsure = true)
                    // Less than the part alone is left from an FDD cell.
                    told < LEAST -> primary.copy(timingAdvance = null)
                    else -> primary.copy(timingAdvance = (told - PART).coerceAtLeast(0))
                }
                sim.copy(cells = sim.cells.map { if (it === primary) changed else it })
            }
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims))
        }
    }
}
