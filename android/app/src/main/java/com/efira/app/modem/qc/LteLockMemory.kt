package com.efira.app.modem.qc

import android.content.Context
import com.efira.app.modem.CellLock

/** The LTE cell locks set on a modem that takes one but has no request to read it ([QmiForcing.olderLteLock]), by SIM (1, 2). */
internal interface LteLocksKept {
    /** The cells last set; null when the app never set any on this SIM. */
    fun get(sim: Int): List<CellLock>?

    fun set(sim: Int, cells: List<CellLock>)
}

/** [LteLocksKept] in the app's preferences: a lock outlives the app and the phone's restart. */
internal class LteLockMemory(context: Context) : LteLocksKept {
    private val prefs = context.getSharedPreferences("forcing_lte_cells", Context.MODE_PRIVATE)

    override fun get(sim: Int): List<CellLock>? = prefs.getString(key(sim), null)?.let(::parse)

    override fun set(sim: Int, cells: List<CellLock>) = prefs.edit().putString(key(sim), text(cells)).apply()

    private fun key(sim: Int) = "sim$sim"

    companion object {
        fun text(cells: List<CellLock>): String = cells.joinToString(",") { "${it.earfcn}/${it.pci}" }

        fun parse(text: String): List<CellLock> = text.split(',').mapNotNull { cell ->
            val (earfcn, pci) = cell.split('/').map { it.toIntOrNull() }.takeIf { it.size == 2 } ?: return@mapNotNull null
            if (earfcn == null || pci == null) null else CellLock(earfcn, pci)
        }
    }
}
