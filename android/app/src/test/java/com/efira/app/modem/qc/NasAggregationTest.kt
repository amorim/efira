package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NasAggregationTest {
    @Test
    fun parsesMdm9650Tlv0x15SecondaryCarriers() {
        // Captured live from Netgear MR1100 (MDM9650) QMI NAS 0x00AC: PCell B1 (500) + 3 SCells in TLV 0x15.
        val raw = "02370bac006c0002040000000000100800f301f4010100000011040004000000" +
            "120e00f3012806040000007a0001000000130a00f301f40105000000780014010001" +
            "152e0003f3012806040000007a000100000001f301160d050000007e000100000002" +
            "f3012625030000009e000100000003"
        val reply = QmiReply.parse(hexToBytes(raw))
        assertNotNull(reply)
        val agg = NasAggregation.of(reply)

        val p = agg.primary
        assertNotNull(p)
        assertEquals(499, p!!.pci)
        assertEquals(500, p.earfcn)
        assertEquals(1, p.band)
        assertEquals(20_000, p.widthKhz)

        assertEquals(3, agg.secondary.size)
        val s1 = agg.secondary[0]
        assertEquals(1576, s1.earfcn)
        assertEquals(3, s1.band)
        assertEquals(15_000, s1.widthKhz)
        assertTrue(s1.configured)
        assertFalse(s1.active)

        val s2 = agg.secondary[1]
        assertEquals(3350, s2.earfcn)
        assertEquals(7, s2.band)
        assertEquals(20_000, s2.widthKhz)
        assertTrue(s2.configured)
        assertFalse(s2.active)

        val s3 = agg.secondary[2]
        assertEquals(9510, s3.earfcn)
        assertEquals(28, s3.band)
        assertEquals(10_000, s3.widthKhz)
        assertTrue(s3.configured)
        assertFalse(s3.active)
    }
}
