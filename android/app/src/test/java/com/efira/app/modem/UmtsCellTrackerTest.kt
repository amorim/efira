package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 3G RRC from a Shannon modem (SIM 1). */
class UmtsCellTrackerTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun rrc(channel: String, text: String) = L3.umtsRrcMessage(1, 0, 1, channel, hex(text), null, null)

    /** An incoming call's RRC Connection Request (terminatingConversationalCall). */
    private val request = rrc("UL-CCCH", "395b3c3c4d255031a34940fd5b45df200000000000")

    /** Its RRC Connection Setup: CELL_DCH, uplink DPCH power control algorithm 1, TPC step 1 dB. */
    private val setup = rrc(
        "DL-CCCH",
        "30e72b678789a4aa06346913666208c782693a78109e0d420002819fd502c698270b9d3c284f0ea3000144cfe681634c1385ce9e24a78b528002a467" +
            "f340b1a609c2e74f1a53c7a9c00153200018b4afd03c0090088ee1982780090088f95e4928e094c411cfe4028406e21b7037029100",
    )

    /** BCH blocks: MIB, SIB 7 (ul-Interference −106 dBm) and SIB 1's start; SIB 3 (maxAllowedUL-TX-Power 24). */
    private val sib7 = rrc("BCCH-BCH", "1810209e5095402504b42208116432321022f09b1812a07471001000441f90")
    private val sib3 = rrc("BCCH-BCH", "ef4e037a936506fdb6d20a0da040021129ea88800000000000000000000000")

    /** A Radio Bearer Reconfiguration that sets up DC-HSDPA, and a Physical Channel Reconfiguration that continues it. */
    private val dualCarrier = rrc(
        "DL-DCCH",
        "a6621135e337c00c000ef0a6da8ec1047e4303120e870002008b86508000903070fa861644d021411d1e040401171ca30001226161f50c2c89a04282" +
            "3a5c1008022e594a000248c3c3e99859134084c474f83010645cf29c00649d917a7ab5c4fd1ee079d84100856ca8cb1002d304000085e004b8005277" +
            "da101028641940ea800082000197082000124008ffdd6ad582969574a38aa115ebae83877e4113c32cbedff6bfee4a6cccc413d9061024b909a14033" +
            "a194325980d00c2e01e8281729b6a590610257a760",
    )
    private val dualContinues = rrc("DL-DCCH", "dc8ce915baafc10000009248164a38ee457aeba12e43e0")

    /** The secondary HS-DSCH cell: kept while the network continues it, gone with the connection. */
    @Test
    fun theSecondaryCellIsTheOneTheNetworkConfigured() {
        val tracker = UmtsCellTracker(decoder::decode)
        fun secondary() = tracker.snapshot()[0]!!.let { it.secondaryUarfcn to it.secondaryPsc }
        assertTrue(tracker.on(dualCarrier))
        assertEquals(10712 to 300, secondary())
        tracker.on(dualContinues)
        assertEquals(10712 to 300, secondary())
        assertTrue(tracker.on(L3Message(2, 0, 1, L3Layer.UMTS_RRC, false, "DL-DCCH", "RRC Connection Release", "normalEvent", null, null, ByteArray(4))))
        assertEquals(null to null, secondary())
    }

    @Test
    fun aCallsConnectionAndTheCellsBroadcast() {
        val tracker = UmtsCellTracker(decoder::decode)
        assertTrue(tracker.on(request))
        assertEquals("terminatingConversationalCall", tracker.snapshot()[0]!!.cause)
        assertTrue(tracker.on(setup))
        val connected = tracker.snapshot()[0]!!
        assertEquals("CELL_DCH", connected.rrcState)
        assertEquals(1, connected.powerControlAlgorithm)
        assertEquals(1, connected.tpcStepDb)
        assertTrue(tracker.on(sib7))
        assertTrue(tracker.on(sib3))
        assertEquals(-106, tracker.snapshot()[0]!!.ulInterference)
        assertEquals(24, tracker.snapshot()[0]!!.maxTxPower)
        // A repeat changes nothing.
        assertFalse(tracker.on(sib3))
        // The release sets IDLE; the other fields stay.
        val release = L3Message(2, 0, 1, L3Layer.UMTS_RRC, false, "DL-DCCH", "RRC Connection Release", "normalEvent", null, null, ByteArray(4))
        assertTrue(tracker.on(release))
        assertEquals("IDLE", tracker.snapshot()[0]!!.rrcState)
        assertEquals("terminatingConversationalCall", tracker.snapshot()[0]!!.cause)
        // The other SIM has nothing; an LTE message is ignored.
        assertNull(tracker.snapshot()[1])
        assertFalse(tracker.on(L3Message(3, 0, 1, L3Layer.LTE_RRC, false, "DL-DCCH", "RRC Connection Release", null, null, null, ByteArray(2))))
    }
}
