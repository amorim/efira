package com.efira.app.ui.modem

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import com.efira.app.modem.qc.DiagStats
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** SA carriers: which one is the PCell, whether or not the modem names it. */
class NrCarriersTest {
    private fun carriers(pcells: List<Boolean?>): List<Pair<String, Int>> {
        val nr = pcells.mapIndexed { index, pcell -> """{"cc":$index,"pcell":$pcell,"pci":${700 + index},"arfcn":${641760 - index}}""" }
        val diag = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}"""))
        val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 999, arfcn = 1, band = 78)
        val sim = SimRadio(3, 0, "Telekom.de", NetworkMode.NR_SA, listOf(cell), diag = diag)
        return nrCarriers(ResolvedSim(sim, null, ResolvedCell(cell, null), emptyList(), emptyList())).mapIndexed { index, c -> nrTitle(c, index) to c.pci }
    }

    @Test
    fun nrDcsPscellHasItsTitleAndTheScellsCountOn() {
        val nr = listOf(
            """{"cc":0,"pcell":true,"pci":522,"arfcn":647328}""", """{"cc":1,"pcell":false,"pci":955,"arfcn":2070933,"scg":true}""",
            """{"cc":2,"pcell":false,"pci":955,"arfcn":2074267,"scg":true}""", """{"cc":3,"pcell":false,"pci":955,"arfcn":2075934,"scg":true}""",
        )
        val carriers = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}""")).nr
        assertEquals(listOf("PCell", "SCell 1", "SCell 2", "SCell 3"), nrTitles(carriers))
        // An NR leg beside LTE.
        assertEquals(listOf("PSCell", "SCell 1", "SCell 2", "SCell 3"), nrTitles(carriers, leg = true))
        val marked = carriers.map { if (it.arfcn == 2_074_267L) it.copy(pscell = true) else it }
        assertEquals(listOf("PCell", "SCell 1", "PSCell", "SCell 2"), nrTitles(marked))
    }

    @Test
    fun moreCarriersThanALineHoldsPairUp() {
        fun rows(columns: Int, vararg blocks: Int) = CarrierPlan(columns, pairs = false, blocks.toList())
        fun pairs(columns: Int, vararg blocks: Int) = CarrierPlan(columns, pairs = true, blocks.toList())
        assertEquals(rows(1, 1), carrierPlan(1))
        assertEquals(rows(5, 5), carrierPlan(5))
        assertEquals(pairs(3, 6), carrierPlan(6))
        assertEquals(pairs(4, 7), carrierPlan(7))
        // NR-DC on Verizon: n77 and seven n261.
        assertEquals(pairs(4, 8), carrierPlan(8))
        assertEquals(pairs(5, 10), carrierPlan(10))
        assertEquals(pairs(5, 9, 2), carrierPlan(11))
        assertEquals(pairs(5, 10, 6), carrierPlan(16))
        // Three in a line, as picked.
        assertEquals(rows(3, 3), carrierPlan(3, line = 3))
        assertEquals(pairs(2, 4), carrierPlan(4, line = 3))
        assertEquals(pairs(3, 5), carrierPlan(5, line = 3))
        assertEquals(pairs(3, 5, 2), carrierPlan(7, line = 3))
        assertEquals(pairs(3, 6, 6, 2), carrierPlan(14, line = 3))
        // Four, or a narrow page.
        assertEquals(rows(4, 4), carrierPlan(4, line = 4))
        assertEquals(pairs(3, 5), carrierPlan(5, line = 4))
        assertEquals(pairs(4, 8), carrierPlan(8, line = 4))
        // Every carrier has its place, and the first alone only where the count is odd.
        for (line in 3..5) for (count in 1..16) assertEquals(count, carrierPlan(count, line).blocks.sum())
        assertEquals(listOf(listOf(0), listOf(1, 2), listOf(3, 4)), paired(List(5) { it }))
        assertEquals(listOf(listOf(0, 1), listOf(2, 3)), paired(List(4) { it }))
        assertEquals(listOf("PCell/S1", "SCell 2/3", ""), nrPairTitles(listOf("PCell", "SCell 1", "SCell 2", "SCell 3"), 3))
        assertEquals(listOf("PCell", "PSCell/S1"), nrPairTitles(listOf("PCell", "PSCell", "SCell 1"), 2))
    }

    @Test
    fun theFirstCarrierNotNamedAnScellIsThePcellWhereNoneIsNamed() {
        // QMI's serving cell (PCI 999) matches none: the first carrier is taken as the PCell, as on other pages.
        assertEquals(listOf("PCell" to 700, "SCell 1" to 701, "SCell 2" to 702), carriers(listOf(null, null, null)))
        // Named by the modem: its PCell comes first, wherever it was.
        assertEquals(listOf("PCell" to 702, "SCell 1" to 700, "SCell 2" to 701), carriers(listOf(false, false, true)))
    }
}
