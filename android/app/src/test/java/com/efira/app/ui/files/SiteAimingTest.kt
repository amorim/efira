package com.efira.app.ui.files

import com.efira.app.core.CellDetails
import com.efira.app.core.CollectedCell
import com.efira.app.modem.CellRole
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SiteAimingTest {
    private val day = LocalDate.of(2026, 12, 26)

    private fun cell(number: Long, pci: Int, channel: Int, azimuth: Int = -1) = CollectedCell.ofItsOwnSite(
        RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", tac = 7, cellId = 700 * 256 + number, pci = pci, arfcn = channel), 24, day,
    )!!.placedAt(51.27, 6.52, 0).aimed(azimuth)

    private fun aiming(vararg cells: CollectedCell, estimates: Map<Long, Int> = emptyMap()): AimingSite {
        val on = FileCellIndex.build(emptyList(), cells.toList()).collected
        val details = cells.mapNotNull { cell -> estimates[cell.cell]?.let { cell.key to CellDetails(cell.key, azimuth = it, last = day) } }.toMap()
        return AimingSite(on.first().site.mast, "Mill", on, details)
    }

    private val AimingSite.pickedLabels get() = cells.filter { it.key in picked }.map { it.label }

    @Test
    fun aTurnGoesTheShortWay() {
        assertEquals(20f, AimingSite.shortest(350f, 10f), 0f)
        assertEquals(-20f, AimingSite.shortest(10f, 350f), 0f)
        assertEquals("after turns over the north", -10f, AimingSite.shortest(730f, 0f), 0f)
        assertEquals(10f, AimingSite.shortest(-370f, 0f), 0f)
    }

    @Test
    fun oneSectorAfterAnother() {
        val site = aiming(cell(1, 11, 1300), cell(2, 12, 1300), cell(4, 11, 6300), estimates = mapOf(2L to 130))
        assertEquals("those of one PCI", listOf("B3 · 1", "B20 · 4"), site.pickedLabels)
        assertEquals(0, site.degrees)
        site.step(-1)
        assertEquals(359, site.degrees)
        assertTrue(site.keep())
        assertEquals("the next without one, from where the phone thinks it looks", listOf("B3 · 2") to 130, site.pickedLabels to site.degrees)
        site.drag(5f)
        assertFalse("the last", site.keep())
        assertEquals(listOf(359, 135, 359), site.cells.map { site.set[it.key] })
    }

    @Test
    fun aDirectionCanBeTakenBack() {
        val site = aiming(cell(1, 11, 1300, azimuth = 40), estimates = mapOf(1L to 60))
        assertEquals(40, site.degrees)
        site.clear()
        assertTrue(site.set.isEmpty())
        assertEquals(60, site.degrees)
    }
}
