package com.efira.app.modem.shizuku

import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.toJson
import java.util.concurrent.ConcurrentHashMap

/**
 * Each SIM's RRC state from the radio log of a Samsung, whose telephony writes every change of it:
 * `SEM_RILJ: [UNSL]< UNSOL_OEM_RRC_STATE_CHANGED {.rat = NR, .state = 1} [PHONE0]`, 1 connected, 0 idle (seen on an
 * Exynos 2200, Android 16, in 5G SA). Unknown until the first change. [onLine] runs on the log's thread.
 */
internal class SamsungRrcLog {
    private class State(val rat: Rat, val connected: Boolean)

    private val states = ConcurrentHashMap<Int, State>()

    /** Whether [line] was such a change. */
    fun onLine(line: String): Boolean {
        val match = CHANGE.find(line) ?: return false
        val (rat, state, phone) = match.destructured
        val slot = phone.toIntOrNull() ?: return false
        val technology = when (rat) {
            "NR" -> Rat.NR
            "LTE" -> Rat.LTE
            else -> null
        }
        val connected = when (state) {
            "0" -> false
            "1" -> true
            else -> null
        }
        if (technology == null || connected == null) states.remove(slot) else states[slot] = State(technology, connected)
        return true
    }

    /** The log is read anew: what changed meanwhile is not known. */
    fun clear() = states.clear()

    val known: Boolean get() = states.isNotEmpty()

    /** [reading] with the states of the SIMs served on the technology the change was on; the log is ahead of the menu's page. */
    fun apply(reading: Reading.Cells): Reading.Cells {
        val stats = HashMap<Int, String>()
        val sims = reading.snapshot.sims.map { sim ->
            val told = with(sim)
            if (told !== sim) told.diag?.let { stats[sim.slot] = it.toJson().toString() }
            told
        }
        return if (stats.isEmpty()) reading else reading.copy(snapshot = reading.snapshot.copy(sims = sims), stats = reading.stats + stats)
    }

    private fun with(sim: SimRadio): SimRadio {
        val state = states[sim.slot]?.takeIf { it.rat == sim.primary?.rat } ?: return sim
        val before = sim.diag
        if (before?.ratesMeasured == true) return sim
        val own = before ?: DiagStats(1_000L, emptyList(), ratesMeasured = false)
        val told = when (state.rat) {
            Rat.NR -> own.copy(nrRrcState = if (state.connected) "CONNECTED" else "IDLE")
            else -> own.copy(lteRrcState = if (state.connected) "Connected" else "Idle")
        }
        return if (told == before) sim else sim.copy(diag = told)
    }

    companion object {
        /** In every line of a change, to pass over the others cheaply. */
        const val NAME = "UNSOL_OEM_RRC_STATE_CHANGED"
        private val CHANGE = Regex("""\b$NAME\s*\{\s*\.rat = (\w+), \.state = (-?\d+)\}\s*\[PHONE(\d)]""")
    }
}
