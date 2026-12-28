package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.sameLteCarrier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 0xB0C1 naming a cell's carrier by an overlapping band's number: 276 (B1), 2226 (B4), 66712 (B66) are 2137.6 MHz. */
class MibChannelsTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val processor = ModemProcessor(decoder)
    private var number = 0L

    private fun le(value: Int, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }

    private fun mib(earfcn: Int, pci: Int = 244, sim: Int = 1): L3Message =
        L3.parse(++number, 5_000, sim, L3.LTE_MIB_LOG, byteArrayOf(2) + le(pci, 2) + le(earfcn, 4) + le(823, 2) + byteArrayOf(2, 75))!!

    /** An empty paging in 0xB0C0, header version 27. */
    private fun paging(earfcn: Int, pci: Int = 244, sim: Int = 1): L3Message {
        val message = byteArrayOf(0, 0)
        val head = byteArrayOf(0x1B, 0x10, 0x10, 0x0F, 0x90.toByte(), 1) + le(pci, 2) + le(earfcn, 4) + byteArrayOf(4, 0x19, 7, 0, 0, 0, 0) + le(message.size, 2)
        return L3.parse(++number, 5_000, sim, L3.LTE_RRC, head + message)!!
    }

    private fun reading(earfcn: Int, role: CellRole = CellRole.PRIMARY) {
        val cells = listOf(RadioCell(Rat.LTE, role, pci = 244, arfcn = earfcn))
        processor.onReading(RadioSnapshot(SourceKind.QUALCOMM, 4_000, listOf(SimRadio(1, 0, "", NetworkMode.LTE, cells))))
    }

    private fun channels(vararg messages: L3Message) = processor.onLogs(messages.toList()).flatMap { it.messages }.map { it.arfcn }

    @Test
    fun oneCarrierHasANumberInEachOverlappingBand() {
        assertTrue(sameLteCarrier(276, 66712) && sameLteCarrier(276, 2226) && sameLteCarrier(2226, 66712))
        assertFalse(sameLteCarrier(276, 66713))
        // Out of every band: only the number itself.
        assertFalse(sameLteCarrier(276, 60_000))
        assertTrue(sameLteCarrier(60_000, 60_000))
    }

    @Test
    fun aMibTakesTheNumberOfTheCellInUse() {
        reading(276, CellRole.SECONDARY)
        assertEquals(listOf(276, 276, 276), channels(mib(66712), mib(2226), mib(276)))
    }

    @Test
    fun aMibTakesTheNumberOfTheCellsNextMessage() {
        assertEquals(listOf(276, 276), channels(mib(66712), paging(276)))
        // Known from then on.
        assertEquals(listOf(276), channels(mib(2226)))
    }

    @Test
    fun aCellNamedTheSameByItsNextMessageKeepsItsNumber() {
        // One cell may be in both bands (B4 and B66), and the phone moves from one number to the other.
        reading(2226)
        assertEquals(listOf(66712, 66712), channels(mib(66712), paging(66712)))
    }

    @Test
    fun anotherCellSaysNothing() {
        reading(276)
        assertEquals(listOf(66712), channels(mib(66712, pci = 245)))
        assertEquals(listOf(66712), channels(mib(66712, sim = 2)))
        assertEquals(listOf(66713), channels(mib(66713)))
        assertEquals(listOf(66712, 276), channels(mib(66712, pci = 246), paging(276, pci = 247)))
    }

    @Test
    fun theFieldsNameBothNumbers() {
        reading(276)
        val logged = mib(66712)
        val shown = processor.onLogs(listOf(logged)).single().messages.single()
        assertArrayEquals(logged.pdu, shown.pdu)
        assertEquals("276 (logged as 66712, B66)", decoder.decode(shown)!!.find("E-ARFCN")!!.value)
        assertEquals("66712", decoder.decode(logged)!!.find("E-ARFCN")!!.value)
    }
}
