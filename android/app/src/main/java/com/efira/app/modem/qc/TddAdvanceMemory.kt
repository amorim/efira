package com.efira.app.modem.qc

import android.content.Context
import android.os.Build

/** Keeps what [TddAdvance] found on this phone, per modem firmware. */
class TddAdvanceMemory(context: Context) {
    private val prefs = context.getSharedPreferences("tdd_advance", Context.MODE_PRIVATE)
    private val firmware = Build.getRadioVersion().orEmpty()

    fun advance(): TddAdvance = TddAdvance(prefs.getInt(firmware, 0)) { prefs.edit().putInt(firmware, it).apply() }
}
