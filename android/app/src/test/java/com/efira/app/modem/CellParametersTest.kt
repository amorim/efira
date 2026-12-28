package com.efira.app.modem

import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagStats
import org.junit.Assert.assertEquals
import org.junit.Test

/** The card «Cell Parameters» in words ([CellParameters]). */
class CellParametersTest {
    private val names = PlmnNames.parse(sequenceOf("262\tde", "26201\tTelekom", "26202\tVodafone"))
    private val cell = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "01", 1, 7, pci = 494, arfcn = 2850, rsrp = -98.0, rsrq = -11.5)
    private fun sim(vararg carriers: DiagCarrier) =
        ResolvedSim(SimRadio(1, 0, "", NetworkMode.LTE, emptyList(), diag = DiagStats(windowMs = 1_000, carriers = carriers.toList(), nr = emptyList())), null, null, emptyList(), emptyList())
    private fun of(rules: CellRules?, cell: RadioCell = this.cell, sim: ResolvedSim = sim()) = CellParameters.of(sim, cell, rules, names)

    @Test
    fun aCellsRulesAgainstTheSimsLevels() {
        val barred = listOf(MessageFact(FactKind.BARRING_DATA, "50"))
        assertEquals(
            CellParameters(
                "−128 dBm", "30 dB", "23 dBm", "−18 dB", "6.5 dB", "15 dBm", "113 dB", "< −70", "< −118", barred,
                listOf("262 / 01 Telekom · primary", "262 / 02 Vodafone"),
            ),
            // A test network is no operator's.
            of(CellRules(true, -128, -18, 23, 15, true, 58, 10, barred, listOf("262-01", "262-02", "001-01"))),
        )
    }

    @Test
    fun whatACellLeavesOut() {
        // SIB1 without p-Max; SIB3 without thresholds; the lowest RSRQ code is no limit, one network no sharing.
        assertEquals(
            CellParameters("−128 dBm", "30 dB", "UE max", searchOwn = "Always", searchOthers = "Always"),
            of(CellRules(selection = true, minLevel = -128, minQuality = -34, idle = true, networks = listOf("262-01"))),
        )
        assertEquals(CellParameters(), of(null))
        assertEquals(CellParameters(minLevel = "−120 dBm", maxPower = "UE max", minQuality = "−20 dB"), of(CellRules(selection = true, minLevel = -120, minQuality = -20), cell.copy(rsrp = null, rsrq = null)))
    }

    @Test
    fun theModemsOwnPathLossStandsInForTheCells() {
        val own = DiagCarrier(0, 2850, 494, 7, 20.0, 2, -98.0, -10.0, 12.0, 0, 0.0, null, null, null, null, null, null, null, null, null, pathloss = 115.6, rsPower = 18.0)
        assertEquals(CellParameters(referencePower = "18 dBm", pathLoss = "115.6 dB"), of(null, sim = sim(own)))
        assertEquals(CellParameters(referencePower = "15 dBm", pathLoss = "113 dB"), of(CellRules(referencePower = 15), sim = sim(own)))
    }
}
