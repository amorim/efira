package com.efira.app.modem.sec

import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.hexToBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** From when to when a SIM counts as on the NB-IoT cell its broadcast named: no reading tells it. */
class ShannonNbiotStayTest {
    private val state = SdmState()
    private var number = 0L

    /** A message of SIM 2 at [second], by a modem that started at [boot]. */
    private fun heard(second: Int, item: String, boot: Int = 0) =
        QcDecode.log(QcLogRaw(++number, at(second), 2, SdmRaw.signalCode(0x02, 0x81), hexToBytes(item), ticks(second - boot)), shannon = state)

    private fun clock(second: Int, boot: Int) = QcDecode.log(SdmRaw.clock(at(second), ticks(second - boot)), shannon = state)

    /** SIM 2 as read at [second]; [lteAge]: the age of an LTE cell's item, ms. */
    private fun sim(second: Int, lteAge: Int? = null): SimRadio? {
        val items = HashMap<Int, SdmItem>()
        items[SdmRaw.key(0x01, 0x00)] = SdmItem(50, byteArrayOf(0x17))
        if (lteAge != null) items[SdmRaw.key(0x02, 0x02)] = SdmItem(lteAge, LTE_CELL)
        val reading = SdmDecode.reading(SdmRaw(at(second), 900, listOf(SdmSimRaw(1, 7, "Satellite", true, items))), state)
        return (reading as Reading.Cells).snapshot.sims.single()
    }

    private fun SimRadio?.cellId() = this?.primary?.cellId
    private fun at(second: Int) = START + second * 1_000L
    private fun ticks(seconds: Int) = (seconds * 32_768L) and 0xFFFFFFFFL

    @Test
    fun theMasterBlockTellsModeAndBarring() {
        heard(1, MIB)
        heard(2, SIB1)
        val nbiot = sim(3)!!.diag!!.nbiot!!
        assertEquals("Standalone", nbiot.operationMode)
        assertEquals(false, nbiot.accessBarring)
    }

    @Test
    fun aMasterBlockAfterTheCellIsTakenToo() {
        heard(1, SIB1)
        assertNull(sim(2)!!.diag!!.nbiot!!.operationMode)
        heard(3, MIB)
        assertEquals("Standalone", sim(4)!!.diag!!.nbiot!!.operationMode)
    }

    @Test
    fun theLastCellsItemsDoNotEndTheStay() {
        // The LTE cell the SIM left just before is still current by its item's age.
        heard(10, SIB1)
        assertEquals(100, sim(11, lteAge = 2_000)!!.primary!!.pci)
        assertEquals(CELL, sim(14).cellId())
        // Heard anew long after, an LTE cell does end it, once it has been there for a while.
        for (second in 30..36) assertEquals(100, sim(second, lteAge = 100)!!.primary!!.pci)
        assertNull(sim(37).cellId())
        assertEquals(CELL, sim(20).cellId())
    }

    @Test
    fun aRestartedModemEndsTheStay() {
        heard(100, SIB1)
        heard(102, SIB31)
        clock(150, boot = 0)
        assertEquals(CELL, sim(151).cellId())
        // Its clock began at second 200.
        clock(212, boot = 200)
        assertNull(sim(213).cellId())
        assertEquals(CELL, sim(199).cellId())
        assertNull(sim(201).cellId())
        // The next session, by the new clock.
        heard(300, SIB1, boot = 200)
        clock(310, boot = 200)
        assertEquals(CELL, sim(311).cellId())
    }

    @Test
    fun aClockThatWrapsIsNoRestart() {
        val boot = 100 - (1 shl 17)
        heard(90, SIB1, boot)
        clock(110, boot)
        assertEquals(CELL, sim(111).cellId())
    }

    @Test
    fun aCellLongSilentIsNotShown() {
        heard(10, SIB1)
        heard(12, SIB31)
        assertEquals(CELL, sim(10 + 179).cellId())
        assertNull(sim(10 + 181).cellId())
        // Its other blocks go on with the stay: SIB1 stays valid and is not read again.
        heard(1_500, SIB31)
        assertEquals(CELL, sim(1_501).cellId())
        assertNull(sim(1_400).cellId())
        assertEquals(CELL, sim(150).cellId())
    }

    @Test
    fun messagesReadAgainStartNothing() {
        heard(10, SIB1)
        heard(20, SIB1)
        clock(40, boot = 35)
        assertNull(sim(41).cellId())
        heard(10, SIB1)
        heard(20, SIB1)
        assertNull(sim(42).cellId())
    }

    private companion object {
        const val START = 1_700_000_000_000L
        const val CELL = 304003L
        const val MIB = "01010102000500e000c0001a"
        const val SIB1 = "01010203001a00405550c80a621f460094706000ff2e02701b02aca13200000000"
        const val SIB31 = "01010403002000002146c0f9b369657c2577d28829ffd88004dfb77fe1316600238000e8980000"

        /** LTE 0x02 (9.00) of a cell with PCI 100 on EARFCN 1300, without neighbours. */
        val LTE_CELL = hexToBytes("9d63000000000000140500006400000076e40000612600005802000000")
    }
}
