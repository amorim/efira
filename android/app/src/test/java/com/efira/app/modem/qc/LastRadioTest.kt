package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LastRadioTest {
    private val last = LastRadio()

    private fun cell(id: Long?, arfcn: Int?, pci: Int?, band: Int? = null, width: Int? = null) =
        RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "03", 22011, id, pci, arfcn, band, width, rsrp = -91.0)

    /** The primary cells shown by slot after the next reading, with these primary cells by slot. */
    private fun shown(vararg cells: RadioCell?, source: SourceKind = SourceKind.QUALCOMM): List<RadioCell?> {
        val neighbour = RadioCell(Rat.LTE, CellRole.NEIGHBOUR)
        val sims = cells.mapIndexed { slot, cell ->
            SimRadio(slot + 1, slot, "", if (cell == null) NetworkMode.NONE else NetworkMode.LTE, listOfNotNull(cell, neighbour.takeIf { cell != null }))
        }
        val reading = Reading.Cells(RadioSnapshot(source, 0, sims))
        val whole = LastRadio.with(reading, last.of(reading))
        for (sim in whole.snapshot.sims) for (other in sim.neighbours) assertNull(other.arfcn)
        return whole.snapshot.sims.map { it.primary }
    }

    @Test
    fun theSameCellKeepsItsChannelAndPci() {
        shown(cell(5_165_082, 1600, 72, 3, 10_000))
        repeat(3) {
            val kept = shown(cell(5_165_082, null, null)).single()!!
            assertEquals(1600 to 72, kept.arfcn to kept.pci)
            assertEquals(3 to 10_000, kept.band to kept.bandwidthKhz)
            assertEquals(-91.0, kept.rsrp!!, 0.0)
        }
    }

    @Test
    fun anotherCellOrNoneIsNotGuessed() {
        assertNull(shown(cell(1, null, null)).single()!!.pci)
        shown(cell(1, 1600, 72))
        assertNull(shown(cell(2, null, null)).single()!!.arfcn)
        assertNull(shown(cell(null, null, null)).single()!!.arfcn)
        assertNull(shown(null).single())
        // Each SIM has its own.
        shown(cell(1, 1600, 72), cell(2, 1300, 429))
        assertEquals(listOf(1600, 1300), shown(cell(1, null, null), cell(2, null, null)).map { it!!.arfcn })
        assertEquals(listOf(null, null), shown(cell(2, null, null), cell(1, null, null)).map { it!!.arfcn })
    }

    @Test
    fun anIdentityLeftBehindTiesNothing() {
        shown(cell(1, 1600, 72))
        // The next cell's radio with the last one's identity.
        shown(cell(1, 1300, 429))
        assertNull(shown(cell(1, null, null)).single()!!.pci)
        // It stays: the cell has changed its PCI.
        shown(cell(1, 1300, 429))
        assertEquals(429, shown(cell(1, null, null)).single()!!.pci)
    }

    @Test
    fun otherSourcesAndPartlyKnownCellsStay() {
        shown(cell(1, 1600, 72))
        assertNull(shown(cell(1, null, null), source = SourceKind.ANDROID).single()!!.arfcn)
        assertNull(shown(cell(1, 1600, null)).single()!!.pci)
    }
}
