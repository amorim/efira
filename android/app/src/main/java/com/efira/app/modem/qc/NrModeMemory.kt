package com.efira.app.modem.qc

import android.content.Context
import com.efira.app.modem.NrMode
import com.efira.app.modem.Rat

/**
 * Remembers the NR mode (NSA only or SA only) the app set per SIM on a Qualcomm modem. The modem reports only the mode
 * it holds, not who set it, and phones restrict SA themselves (dual-SIM phones keep SA on one SIM, carrier configs drop
 * it). So a mode counts as forcing only while the modem still holds what the app set; any other mode clears it.
 * Survives reboots, as the modem keeps the mode.
 */
class NrModeMemory(context: Context) {
    private val prefs = context.getSharedPreferences("forcing_nr_mode", Context.MODE_PRIVATE)

    /** The mode the app set on the SIM (0-based slot) that the modem still held at the last read; null if none. */
    fun get(slot: Int): NrMode? = prefs.getString(key(slot), null)?.let { name -> NrMode.entries.firstOrNull { it.name == name } }

    /** Records a requested [mode]. SA+NSA is not a forcing and is not stored; [reported] clears the old one. */
    fun asked(slot: Int, mode: NrMode) {
        if (mode != NrMode.BOTH) prefs.edit().putString(key(slot), mode.name).apply()
    }

    /** Takes the mode the modem reports (null if none); a different mode clears the memory. */
    fun reported(slot: Int, mode: NrMode?) {
        if (mode != null && get(slot)?.let { it != mode } == true) prefs.edit().remove(key(slot)).apply()
    }

    private fun key(slot: Int) = "slot$slot"

    /**
     * True if the app removed NR from the SIM's technologies (0-based slot) and the modem still has it off. Dual-SIM
     * phones drop NR on the non-data SIM themselves; only the app's removal counts as forcing.
     */
    fun nrOffByApp(slot: Int): Boolean = prefs.getBoolean(offKey(slot), false)

    /** Records requested [technologies]: a set without NR is remembered, one with NR or the phone's own ([byPhone]) clears it. */
    fun askedTechnologies(slot: Int, technologies: Set<Rat>, byPhone: Boolean = false) {
        prefs.edit().apply { if (Rat.NR in technologies || byPhone) remove(offKey(slot)) else putBoolean(offKey(slot), true) }.apply()
    }

    /** Clears the memory once the modem has NR back (turned on outside the app or by the phone). */
    fun reportedTechnologies(slot: Int, technologies: Set<Rat>) {
        if (Rat.NR in technologies && nrOffByApp(slot)) prefs.edit().remove(offKey(slot)).apply()
    }

    private fun offKey(slot: Int) = "nroff$slot"
}
