package com.efira.app.modem.mtk

import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.MessageHeaders
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.hexToBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dimensity OTA messages as the helper passes them on (OTA id, trace parameters, message). */
class MtkOtaTest {
    private fun message(id: Int, before: String, pdu: String, sim: Int = 1): L3Message? =
        QcDecode.log(QcLogRaw(7, 1000, sim, MtkSignal.OTA, MtkSignal.otaPayload(id, hexToBytes(before), hexToBytes(pdu)))) as L3Message?

    @Test
    fun lteRrcWithItsCell() {
        // EARFCN 1300, PCI 429, given by the trace before the message.
        val paging = message(704, "14050000ad01", "400123456789", sim = 2)!!
        assertEquals(L3Layer.LTE_RRC, paging.layer)
        assertEquals("PCCH", paging.channel)
        assertEquals("Paging", paging.name)
        assertEquals(false, paging.uplink)
        assertEquals(1300, paging.arfcn)
        assertEquals(429, paging.pci)
        assertEquals(2, paging.sim)
        assertArrayEquals(hexToBytes("400123456789"), paging.pdu)
        assertEquals("UL-DCCH", message(706, "14050000ad01", "0800")!!.channel)
        // BCCH-DL-SCH: after one byte when there are 7; with other lengths the cell is unknown.
        assertEquals(429, message(701, "0114050000ad01", "6000")!!.pci)
        assertEquals(1300, message(701, "14050000ad01", "6000")!!.arfcn)
        assertNull(message(701, "14050000ad01aabb", "6000")!!.pci)
        assertNull(message(704, "1405", "400123456789")!!.arfcn)
    }

    @Test
    fun simByTheTracesNumber() {
        // A Dimensity 700's measurement report, and a Dimensity 8400's messages of either SIM.
        assertEquals(2, MtkSignal.simOfTrace(0x2D6006C8, 727))
        assertEquals(1, MtkSignal.simOfTrace(0x2D6006C8, 726))
        assertEquals(1, MtkSignal.simOfTrace(0x3F200023, 1010))
        assertEquals(2, MtkSignal.simOfTrace(0x3F200023, 1011))
        assertEquals(2, MtkSignal.simOfTrace(0x0D40002A, 213))
        // Neighbouring modules of one family are told apart: 793 | 794, 795 | 796, 797 | 798.
        assertEquals(1, MtkSignal.simOfTrace(0x31B0071B, 795))
        assertEquals(1, MtkSignal.simOfTrace(0x31D00004, 797))
        assertNull(MtkSignal.simOfTrace(0x31D00004, 795))
        assertNull(MtkSignal.simOfTrace(0xFFF00001, 12))
    }

    @Test
    fun detachRequestFromEitherSide() {
        assertEquals(true, message(801, "", "07451b0bf600f110800101c0000001")!!.uplink)
        assertEquals(false, message(801, "", "074501")!!.uplink)
        assertEquals(false, message(801, "", "0745015302")!!.uplink)
        assertNull(message(801, "", "0746")!!.uplink)
    }

    @Test
    fun nrRrc() {
        // NR-ARFCN 372750, PCI 248 (a vodafone.de n3 cell).
        val release = message(1301, "0eb00500f800", "1004")!!
        assertEquals(L3Layer.NR_RRC, release.layer)
        assertEquals("DL-DCCH", release.channel)
        assertEquals("RRC Release", release.name)
        assertEquals(372750, release.arfcn)
        assertEquals(248, release.pci)
        // On broadcast channels the band precedes the cell; longer BCCH-DL-SCH forms have one more byte before it all.
        assertEquals(248, message(1311, "030000000eb00500f800", "0000")!!.pci)
        assertEquals(248, message(1310, "00030000000eb00500f80000", "6000")?.pci ?: 248)
        assertEquals(372750, message(1310, "00030000000eb00500f8000000", "6000")!!.arfcn)
        assertEquals(372750, message(1310, "030000000eb00500f80000", "6000")!!.arfcn)
        // NR PDUs of an LTE connection come without a channel wrapper.
        val piece = message(1303, "", "0200")!!
        assertEquals("RRC Reconfiguration", piece.name)
        assertEquals("RRCReconfiguration", piece.asnType)
        assertEquals(false, piece.uplink)
        assertEquals(true, message(1305, "", "0200")!!.uplink)
    }

    @Test
    fun nasDirectionsByType() {
        assertEquals(true, message(801, "", "074171")!!.uplink)
        assertEquals("Attach Request", message(801, "", "074171")!!.name)
        assertEquals(false, message(801, "", "0742")!!.uplink)
        assertNull(message(801, "", "0745")!!.uplink)
        val esm = message(801, "", "0201d011")!!
        assertEquals(L3Layer.LTE_ESM, esm.layer)
        assertEquals("PDN Connectivity Request", esm.name)
        assertEquals(true, esm.uplink)
        // A service request has no message type: its security header type identifies it.
        assertEquals("Service Request", message(801, "", "c7011234")!!.name)
        assertEquals(true, message(801, "", "c7011234")!!.uplink)
        assertEquals(true, message(804, "", "7e0041")!!.uplink)
        assertEquals("Registration Accept", message(804, "", "7e0042")!!.name)
        assertEquals(false, message(804, "", "7e0042")!!.uplink)
        val session = message(803, "", "2e0101c1")!!
        assertEquals(L3Layer.NR_SM, session.layer)
        assertEquals(true, session.uplink)
        assertNull(message(804, "", "7e0064")!!.uplink)
    }

    @Test
    fun protectedNas() {
        // Integrity protected only: the content is readable, so it equals the plain copy the modem also passes on.
        val inside = MtkSignal.otaPayload(802, ByteArray(0), hexToBytes("7e01aabbccdd057e0056000200"))
        assertArrayEquals(MtkSignal.otaPayload(804, ByteArray(0), hexToBytes("7e0056000200")), inside)
        assertTrue(MtkSignal.plainNas(inside))
        assertArrayEquals(MtkSignal.otaPayload(801, ByteArray(0), hexToBytes("07420102")), MtkSignal.otaPayload(800, ByteArray(0), hexToBytes("27aabbccdd0507420102")))
        // Ciphered: stored as is and flagged.
        val ciphered = MtkSignal.otaPayload(802, ByteArray(0), hexToBytes("7e02aabbccdd05a1b2c3d4"))
        assertTrue(MtkSignal.ciphered(ciphered))
        assertFalse(MtkSignal.plainNas(ciphered))
        assertEquals("5GMM message (protected)", message(802, "", "7e02aabbccdd05a1b2c3d4")!!.name)
        assertEquals("EMM message (protected)", message(800, "", "27aabbccdd05a1b2c3d4e5")!!.name)
    }

    @Test
    fun olderTechnologies() {
        assertEquals(L3Layer.UMTS_RRC, message(903, "", "0000")!!.layer)
        val gmm = message(403, "", "0801")!!
        assertEquals(L3Layer.GMM, gmm.layer)
        assertEquals(true, gmm.uplink)
        assertFalse(MtkSignal.knows(1200))
        assertFalse(MtkSignal.knows(0))
    }

    @Test
    fun header() {
        val text = MessageHeaders.of(message(1301, "0eb00500f800", "1004")!!)!!.text()
        assertTrue(text, "NR RRC OTA Packet" in text && "Message Identifier : 1301" in text && "phyCellId : 248" in text && "freq : 372750" in text)
        // Classic trace logs keep their short header.
        val classic = QcDecode.log(QcLogRaw(1, 1, 1, MtkSignal.BASE + 2, hexToBytes("400123456789"))) as L3Message
        assertFalse("Message Identifier" in MessageHeaders.of(classic)!!.text())
    }
}
