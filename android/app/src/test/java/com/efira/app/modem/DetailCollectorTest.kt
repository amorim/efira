package com.efira.app.modem

import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.asn1.NamedCell
import com.efira.app.modem.log.Timed
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Test

class DetailCollectorTest {
    private val served = ArrayList<Timed<RadioCell>>()
    private val messages = ArrayList<L3Message>()
    private val samples = ArrayList<Sample>()
    private val cells = CellCollector(0, { slot, at -> if (slot == 0) served.filter { it.at <= at } else emptyList() }, { slot, at -> if (slot == 0) messages.filter { it.at <= at } else emptyList() })
    private val details = DetailCollector(cells, { slot, at -> if (slot == 0) samples.filter { it.at <= at } else emptyList() }) { _, _, cell -> if (cell.pci == 30) 8 else null }

    /** Served from [second] on, with its SIB1. */
    private fun on(second: Int, number: Long, pci: Int, rat: Rat = Rat.LTE) {
        val cell = RadioCell(rat, CellRole.PRIMARY, "262", "02", tac = 10, cellId = 256_000 + number, pci = pci, arfcn = 1300)
        served += Timed(second * 1000L, cell)
        val fact = MessageFact(FactKind.CELL, "", cells = listOf(NamedCell(rat, 1300, pci, id = cell.cellId!!, area = 10, network = 262_002)))
        messages += L3Message(1, second * 1000L + 100, 1, if (rat == Rat.NR) L3Layer.NR_RRC else L3Layer.LTE_RRC, false, "BCCH-DL-SCH", "SIB1", null, pci, 1300, ByteArray(0), facts = listOf(fact))
    }

    private fun sample(second: Int, number: Long, width: Int?, ports: Int?, rat: Rat = Rat.LTE) {
        samples += Sample(
            at = second * 1000L, cellId = 256_000 + number, rsrp = -90.0, rsrq = null, sinr = null, rssi = null, s1Rsrp = null, s1Sinr = null, s1Rssi = null,
            pusch = null, down = null, up = null, rbs = null, mods = null, ulMods = null, ranks = null, rat = rat, widthKhz = width, ports = ports,
        )
    }

    /** "second cell: width×lead ports×lead". */
    private fun told(seconds: Int): List<String> {
        fun text(at: Any, each: DetailCollector.Told) = "$at ${each.cell.cellId!! - 256_000}: ${each.width?.run { "$value×$lead" }} ${each.ports?.run { "$value×$lead" }}"
        return (0..seconds).flatMap { second ->
            cells.upTo(second * 1000L)
            details.upTo(second * 1000L).map { text(second, it) }
        } + details.rest().map { text("end", it) }
    }

    @Test
    fun aStaysFiguresAreToldSoonAndAtItsEnd() {
        on(0, 1, 11)
        on(20, 2, 12)
        for (second in 0..19) sample(second, 1, 20_000, if (second < 2) 4 else 2)
        for (second in 20..40) sample(second, 2, 10_000, if (second == 21) 2 else 4)
        // The first two seconds of each are the last cell's; the second cell's ports are 4.
        assertEquals(listOf("9 1: 20000×8 2×8", "20 1: 20000×10 2×10", "29 2: 10000×8 4×8", "end 2: 10000×11 4×11"), told(40))
    }

    @Test
    fun anotherCellsReadingsAreNotTaken() {
        on(0, 1, 11)
        for (second in 0..12) sample(second, if (second % 2 == 0) 1 else 7, if (second % 2 == 0) 20_000 else 5_000, null)
        assertEquals(listOf("end 1: 20000×6 null"), told(12))
    }

    @Test
    fun anNrCellsPortsAreThoseOfRrcWhereTheModemHasNone() {
        on(0, 1, 30, Rat.NR)
        for (second in 0..9) sample(second, 1, 100_000, null, Rat.NR)
        assertEquals(listOf("9 1: 100000×8 8×8"), told(9))
    }
}
