package com.efira.app.modem.unisoc

import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.withoutTsAdvance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class UnisocAirTest {
    /** The size of a block tells the MCS table (TS 36.213 tables 7.1.7.1-1, 7.1.7.1-1A and 7.1.7.2.1-1). */
    @Test
    fun theTableOfAnLteBlock() {
        assertEquals(4, UnisocAir.lteBitsPerSymbol(14, 100, 25_456))
        assertEquals(6, UnisocAir.lteBitsPerSymbol(18, 100, 32_856))
        assertEquals(6, UnisocAir.lteBitsPerSymbol(14, 100, 39_232))
        assertEquals(8, UnisocAir.lteBitsPerSymbol(27, 100, 97_896))
        assertEquals(4, UnisocAir.lteBitsPerSymbol(10, 12, 3_624))
        assertEquals(2, UnisocAir.lteBitsPerSymbol(4, 3, 392))
        // System information: 328 bits on 25 blocks.
        assertNull(UnisocAir.lteBitsPerSymbol(10, 25, 328))
    }

    /** Blocks sent on NR: MCS 14 is 64QAM with 256QAM's table and 16QAM without it, MCS 0 the same in both (TS 38.214 tables 5.1.3.1-2 and 6.1.4.1-1). */
    @Test
    fun theTableOfAnNrBlockSent() {
        assertEquals(6, UnisocAir.nrBitsPerSymbol(14, 81, 42_016))
        assertEquals(4, UnisocAir.nrBitsPerSymbol(14, 81, 25_608))
        assertEquals(2, UnisocAir.nrBitsPerSymbol(0, 81, 2_792))
        assertEquals(8, UnisocAir.nrBitsPerSymbol(20, 100, 79_896))
        assertNull(UnisocAir.nrBitsPerSymbol(14, 81, 4_000))
        assertNull(UnisocAir.nrBitsPerSymbol(29, 81, 42_016))
    }

    /** Channels of the middles and spacings as the modem's reports of n3, 106 blocks, and n78, 217, had them. */
    @Test
    fun whereAnNrCarrierLies() {
        assertEquals(listOf<Long?>(373_020, 354_020, 630_000, null, null), listOf(1_865_100L, 1_770_100, 3_450_000, 0, 3_450_001).map(UnisocSim::nrArfcn))
        assertEquals(15, UnisocSim.nrSpacing(1_865_100, 371_112, 106))
        assertEquals(30, UnisocSim.nrSpacing(3_450_000, 627_396, 217))
        // The bandwidth part is not the whole carrier.
        assertNull(UnisocSim.nrSpacing(1_865_100, 371_112, 48))
        assertNull(UnisocSim.nrSpacing(0, 0, 0))
    }

    @Test
    fun anAdvanceInTs() {
        val lte = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, timingAdvance = 176)
        assertEquals(11, lte.withoutTsAdvance("UMS9632").timingAdvance)
        assertEquals(176, lte.withoutTsAdvance("SM8650").timingAdvance)
        val nr = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, timingAdvanceUs = 24)
        assertNull(nr.withoutTsAdvance("UMS9632").timingAdvanceUs)
        assertEquals(24, nr.withoutTsAdvance(null).timingAdvanceUs)
    }

    /** A reading is of the second gone by, and what the modem said last may be newer than its end. */
    @Test
    fun aChannelAskedForASecondEarlier() {
        val two = UnisocGsm { _, _, _ -> }
        fun take(code: Int, size: Int, fill: ByteBuffer.() -> Unit) =
            two.take(code, 0, ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array(), 0, size, 10_300)
        take(0x0003, 272) { putInt(12, 9); position(16); put(byteArrayOf(6, 0x2E, 0x0F, 0x04, 5, 0x63, 0x41, 0, 0)) }
        take(0x015C, 40) { putInt(12, 23).put(16, 9).put(17, 1) }
        take(0x0002, 44) { putInt(16, 18); position(20); put(byteArrayOf(6, 0x15, 0x22, 0x20, 0x02)) }
        val channel = two.gsm(10_000).dedicated!!
        assertEquals(listOf<Any?>(9, 1, 34, 32, 0, 1), listOf(channel.txLevel, channel.timingAdvance, channel.rxLevFull, channel.rxLevSub, channel.rxQualFull, channel.rxQualSub))
        assertNull(two.gsm(13_000).dedicated)
    }
}
