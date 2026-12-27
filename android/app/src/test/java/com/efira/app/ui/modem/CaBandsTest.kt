package com.efira.app.ui.modem

import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The «LTE CA Bands» of the cells a SIM lists. */
class CaBandsTest {
    private fun lte(role: CellRole, band: Int?) = RadioCell(Rat.LTE, role, pci = 1, arfcn = 1_300, band = band)

    @Test
    fun theCellsBandsThePcellFirst() {
        val cells = listOf(lte(CellRole.SECONDARY, 3), lte(CellRole.PRIMARY, 7), lte(CellRole.SECONDARY, 1), lte(CellRole.NEIGHBOUR, 20), RadioCell(Rat.NR, CellRole.SECONDARY, pci = 2, band = 78))
        assertEquals(listOf(7, 3, 1), caBands(cells))
        assertNull(caBands(cells.filter { it.role != CellRole.SECONDARY }))
        assertNull(caBands(listOf(lte(CellRole.PRIMARY, 7), RadioCell(Rat.NR, CellRole.SECONDARY, pci = 2, band = 78))))
        assertNull(caBands(listOf(lte(CellRole.PRIMARY, 7), lte(CellRole.SECONDARY, null))))
        assertNull(caBands(listOf(RadioCell(Rat.NR, CellRole.PRIMARY, pci = 2, band = 78))))
    }
}
