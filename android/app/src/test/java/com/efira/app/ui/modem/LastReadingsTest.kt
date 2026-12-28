package com.efira.app.ui.modem

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LastReadingsTest {
    private val cell = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "01", tac = 1, cellId = 35_052_553, pci = 160, arfcn = 3749, rsrp = -96.0)

    private fun sim(slot: Int, served: Boolean = true) = ResolvedSim(
        SimRadio(slot + 1, slot, "Telekom.de", if (served) NetworkMode.LTE_CA else NetworkMode.NONE, if (served) listOf(cell) else emptyList(), limited = served),
        null, if (served) ResolvedCell(cell, null, null) else null, emptyList(), emptyList(),
    )

    @Test
    fun nothingIsKeptBeforeAReadingWithASim() {
        val last = LastReadings()
        last.take(emptyList(), null, 0)
        assertNull(last.gone)
        assertNull(last.served(0))
    }

    @Test
    fun aModemWithoutSimsLeavesThoseOfTheLastReading() {
        val last = LastReadings()
        last.take(listOf(sim(0, served = false), sim(1)), SourceKind.QUALCOMM, 1_000)
        last.take(emptyList(), null, 0)
        val gone = last.gone!!
        assertEquals(listOf(0, 1), gone.sims.map { it.sim.slot })
        assertEquals(SourceKind.QUALCOMM, gone.source)
        // As SIMs without service: the pages then take the kept reading.
        assertTrue(gone.sims.all { it.primary == null && it.sim.cells.isEmpty() && it.sim.mode == NetworkMode.NONE && !it.sim.limited })
        assertNull(last.served(0))
        assertEquals(1_000L, last.served(1)!!.at)
    }

    @Test
    fun theKeptReadingOutlivesReadingsWithoutACell() {
        val last = LastReadings()
        val served = sim(1)
        last.take(listOf(served), SourceKind.QUALCOMM, 1_000)
        // After the restart Android reads the SIM first, without a cell.
        last.take(listOf(sim(1, served = false)), SourceKind.ANDROID, 9_000)
        assertSame(served, last.served(1)!!.sim)
        assertEquals(SourceKind.QUALCOMM, last.served(1)!!.source)
        assertEquals(1_000L, last.served(1)!!.at)
    }

    @Test
    fun theShownSimIsKeptAsThePageHasIt() {
        val last = LastReadings()
        val shown = sim(1)
        last.take(listOf(sim(0), sim(1)), SourceKind.SHIZUKU, 1_000, shown)
        assertSame(shown, last.served(1)!!.sim)
        assertEquals(0, last.served(0)!!.sim.sim.slot)
    }
}
