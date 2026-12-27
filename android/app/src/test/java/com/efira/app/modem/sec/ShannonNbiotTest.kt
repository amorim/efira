package com.efira.app.modem.sec

import com.efira.app.modem.Reading
import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.IdMask
import com.efira.app.modem.log.KnownIds
import com.efira.app.modem.log.SignalMask
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.NbiotReads
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * NB-IoT RRC of a Shannon modem (LTE 0x81; Exynos 5400, interface 9.00): the broadcast of a geostationary NTN cell, PLMN
 * 901-98 on band 256.
 */
class ShannonNbiotTest {
    /** What the Shannon decoder keeps between packets: each test its own. */
    private val sdm = SdmState()

    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun raw(payload: ByteArray, at: Long = 1_000) = QcLogRaw(5, at, 2, SdmRaw.signalCode(0x02, 0x81), payload)

    private fun message(payload: String) = SdmDecode.log(raw(hex(payload)), sdm) as L3Message

    /** The first field named [name], in depth. */
    private fun AsnNode.field(name: String): AsnNode? = if (this.name == name) this else children.firstNotNullOfOrNull { it.field(name) }

    private fun L3Message.value(name: String) = decoder.decode(this)?.field(name)?.value

    @Test
    fun masterInformationBlock() {
        // Fragment 1 of 1, message id 1, BCCH-BCH (2), downlink (0), 5 bytes.
        val mib = message("01010102000500e000c0001a")
        assertEquals(L3Layer.LTE_RRC, mib.layer)
        assertEquals("BCCH-BCH-NB", mib.channel)
        assertEquals("Master Information Block-NB", mib.name)
        assertEquals(false, mib.uplink)
        assertNotNull(decoder.decode(mib)?.field("standalone-r13"))
    }

    @Test
    fun systemInformationOfASatelliteCell() {
        val sib1 = message("01010203001a00405550c80a621f460094706000ff2e02701b02aca13200000000")
        assertEquals("BCCH-DL-SCH-NB", sib1.channel)
        assertEquals("System Information Block Type 1-NB", sib1.name)
        assertEquals("256", sib1.value("freqBandIndicator-r13"))
        // Barred to phones on the ground, open to those that know NTN.
        assertEquals("barred", sib1.value("cellBarred-r13"))
        assertEquals("notBarred", sib1.value("cellBarred-NTN-r17"))

        val sib2 = message("01010303001a000002403e7fca6950f10cbb82005d8850406196eec01c1a00e000")
        assertEquals("System Information-NB", sib2.name)
        assertEquals("ms8000", sib2.value("t318-r17"))

        // SIB31-NB: the serving satellite's position (1.3 m) and the scheduling offset (ms).
        val sib31 = message("01010403002000002146c0f9b369657c2577d28829ffd88004dfb77fe1316600238000e8980000")
        assertEquals("System Information-NB", sib31.name)
        assertEquals("31903141", sib31.value("positionX-r17"))
        assertEquals("5751383", sib31.value("positionY-r17"))
        assertEquals("-744950", sib31.value("positionZ-r17"))
        assertEquals("550", sib31.value("k-Offset-r17"))
    }

    @Test
    fun theItemsHeadIsKeptForItsHeaderAndTheLog() {
        val mib = message("01010102000500e000c0001a")
        val header = SdmDecode.header(mib, mib.head!!)!!
        assertEquals("Shannon NB-IoT RRC OTA Packet", header.name)
        assertEquals("2 (BCCH-BCH-NB)", header.field("Channel")?.value)
        // The message id is not kept.
        assertArrayEquals(hex("01010002000500e000c0001a"), SdmDecode.rawOf(mib)!!.payload)
    }

    @Test
    fun anAnonymousCopyNamesNeitherTheCellNorTheSatellitesPlace() {
        val known = KnownIds()
        val mask = SignalMask(decoder, known)
        val ids = IdMask(Random(1), known)
        fun masked(payload: String) = SdmDecode.log(mask.masked(SignalMask.Hearing(sdm).of(raw(hex(payload)))!!, ids)!!, sdm) as L3Message

        val sib1 = masked("01010203001a00405550c80a621f460094706000ff2e02701b02aca13200000000")
        assertEquals("System Information Block Type 1-NB", sib1.name)
        assertEquals("256", sib1.value("freqBandIndicator-r13"))
        assertNotEquals("'0000000001001010001110000011'B", sib1.value("cellIdentity-r13"))
        assertNotEquals("'0000111110100011'B", sib1.value("trackingAreaCode-r13"))

        val sib31 = masked("01010403002000002146c0f9b369657c2577d28829ffd88004dfb77fe1316600238000e8980000")
        assertEquals("550", sib31.value("k-Offset-r17"))
        // The delay to the ground station follows the satellite through the day: it would tell the time.
        assertEquals("0", sib31.value("nta-Common-r17"))
        for ((axis, place) in listOf("X" to "31903141", "Y" to "5751383", "Z" to "-744950")) assertNotEquals(place, sib31.value("position$axis-r17"))
    }

    @Test
    fun aSib1CutShortIsAMessageWithoutACell() {
        assertEquals("BCCH-DL-SCH-NB", message("01010203000c00405550c80a621f4600947060").channel)
        assertNull(reading(round(2_000))!!.primary)
    }

    /** SIM 2 in a round: Android lists it, the modem names no cell in any item. */
    private fun round(at: Long, known: Boolean = true) =
        SdmRaw(at, 900, listOf(SdmSimRaw(1, 7, "Skylo", known, mapOf(SdmRaw.key(1, 0) to SdmItem(100, byteArrayOf(0x17))))))

    private fun reading(raw: SdmRaw, state: SdmState = sdm) = (SdmDecode.reading(raw, state) as? Reading.Cells)?.snapshot?.sims?.single()

    @Test
    fun theReadingTakesTheCellFromItsBroadcast() {
        val sib1 = "01010203001a00405550c80a621f460094706000ff2e02701b02aca13200000000"
        // Nothing heard yet: no cell.
        assertNull(reading(round(900))!!.primary)
        message("01010102000500e000c0001a")
        message(sib1)
        val sim = reading(round(2_000))!!
        val cell = sim.primary!!
        assertEquals("901", cell.mcc)
        assertEquals("98", cell.mnc)
        assertEquals(4003, cell.tac)
        assertEquals(304003L, cell.cellId)
        assertEquals("B256", cell.bandName)
        assertNull(cell.arfcn)
        assertNull(cell.rsrp)
        assertEquals("Standalone", sim.diag!!.nbiot!!.operationMode)
        // Off again: the SIM goes, and a later round without a cell doesn't bring the old one back.
        assertNull(reading(round(3_000, known = false)))
        assertNull(reading(round(9_000, known = false)))
        assertNull(reading(round(10_000))!!.primary)
        // Nor does its message, decoded again.
        message(sib1)
        assertNull(reading(round(11_000))!!.primary)
        // The moment before, read again from the log, still has it.
        assertEquals(304003L, reading(round(2_500), sdm.copy())!!.primary!!.cellId)
        assertNull(reading(round(900), sdm.copy())!!.primary)
    }

    private fun hear(at: Long, payload: String) = SdmDecode.log(raw(hex(payload), at), sdm)

    private fun with(raw: SdmRaw, key: Int, item: SdmItem, subscription: Int = 7) = raw.sims.single().let {
        SdmRaw(raw.at, raw.icd, listOf(SdmSimRaw(it.slot, subscription, it.carrier, it.known, it.items + (key to item))))
    }

    @Test
    fun anotherSimInTheSlotIsNotOnTheCell() {
        hear(1_000, SIB1)
        assertNotNull(reading(round(2_000))!!.primary)
        fun other(at: Long) = reading(SdmRaw(at, 900, listOf(SdmSimRaw(1, 46, "Other", true, round(at).sims.single().items))))!!
        assertNull(other(10_000).primary)
        // Until it hears it itself, at once or once the first one's stay is over.
        for (at in listOf(11_000L, 30_000L)) {
            hear(at, SIB1)
            assertNotNull(other(at + 1_000).primary)
            assertNull(reading(round(at + 9_000))!!.primary)
        }
    }

    /** Android's list of SIMs lags behind: for a round it has the one that was in the slot before. */
    @Test
    fun theSimListedLateIsOnTheCell() {
        hear(1_000, SIB1)
        reading(SdmRaw(1_500, 900, listOf(SdmSimRaw(1, 46, "Before", true, round(1_500).sims.single().items))))
        for (at in 2_500L..60_000 step 1_000) assertNotNull(reading(round(at))!!.primary)
    }

    /** No level at all: the broadcast itself says that the cell is there. */
    @Test
    fun aBroadcastHeardAgainKeepsTheCell() {
        val sib31 = "01010403002000002146c0f9b369657c2577d28829ffd88004dfb77fe1316600238000e8980000"
        for (minute in 0L until 10) {
            hear(1_000 + minute * 60_000, if (minute % 2 == 0L) SIB1 else sib31)
            assertNotNull(reading(round(50_000 + minute * 60_000))!!.primary)
        }
        assertEquals(1_000L, SdmDecode.nbiotSince(1, 600_000, sdm))
        // A moment long past has it too.
        assertNotNull(reading(round(290_000), sdm.copy())!!.primary)
        assertNull(reading(round(900_000))!!.primary)
    }

    /** The next cell without a MIB of its own doesn't have the last one's mode. */
    @Test
    fun theModeIsTheCellsOwn() {
        hear(500, "01010102000500e000c0001a")
        hear(1_000, SIB1)
        assertEquals("Standalone", reading(round(2_000))!!.diag!!.nbiot!!.operationMode)
        hear(3_000, SIB1.replace("1f46", "1f48"))
        assertEquals("Standalone", reading(round(4_000))!!.diag!!.nbiot!!.operationMode)
        hear(5_000, OTHER)
        val next = reading(round(6_000))!!
        assertEquals(304002L, next.primary!!.cellId)
        assertNull(next.diag!!.nbiot!!.operationMode)
    }

    /** LTE PHY cell info of a cell measured just before the broadcast was read: the reading is of the time before. */
    @Test
    fun anOlderLteCellDoesNotEndIt() {
        hear(1_000, SIB1)
        val lte = hex("9d630000" + "00000000" + "14050000" + "6300" + "0000" + "76e4" + "0000" + "61260000" + "58020000" + "00")
        fun lte(at: Long, age: Int) = reading(with(round(at), SdmRaw.key(2, 2), SdmItem(age, lte)))!!.primary!!
        assertEquals(1300, lte(1_200, 500).arfcn)
        assertEquals(304003L, lte(6_000, 5_300).cellId)
        // One really newer does.
        assertEquals(1300, lte(7_000, 100).arfcn)
        assertEquals(1300, lte(13_000, 100).arfcn)
        assertNull(reading(round(14_000))!!.primary)
    }

    @Test
    fun aMessageHandedOverLateDoesNotOpenTheCellAgain() {
        hear(1_000, SIB1)
        for (at in listOf(3_000L, 9_000L)) reading(round(at, known = false))
        hear(2_000, SIB1)
        assertNull(reading(round(10_000))!!.primary)
        hear(11_000, SIB1)
        assertNotNull(reading(round(12_000))!!.primary)
    }

    /** Android's list of SIMs may be empty once: the broadcast would not be read again. */
    @Test
    fun oneGapDoesNotEndIt() {
        hear(1_000, SIB1)
        assertNotNull(reading(round(2_000))!!.primary)
        assertNull(reading(round(3_000, known = false)))
        assertNotNull(reading(round(4_000))!!.primary)
    }

    /** Airplane mode, or no signal: the SIM stays listed, and nothing says that the cell is gone. */
    @Test
    fun aCellNothingTellsOfAnyMoreIsNotShown() {
        hear(1_000, SIB1)
        fun shown(at: Long, levelAge: Int?) = reading(if (levelAge == null) round(at) else with(round(at), SdmDecode.androidLevelKey, SdmDecode.androidLevel(levelAge, -130, -14, 0)!!))!!.primary != null
        assertEquals(true, shown(100_000, null))
        assertEquals(true, shown(600_000, 51_000))
        assertEquals(false, shown(900_000, 200_000))
        assertEquals(false, shown(86_400_000, null))
        // The signal is back: the same cell, its broadcast not read again.
        assertEquals(true, shown(86_500_000, 300))
    }

    /** Old messages handed over at once have one time: the newest names the cell. */
    @Test
    fun ofMessagesOfOneMomentTheLastCounts() {
        for ((number, sib) in listOf(1L to SIB1, 2L to SIB1.replace("1f46", "1f48"), 1L to SIB1)) SdmDecode.log(QcLogRaw(number, 1_000, 2, SdmRaw.signalCode(0x02, 0x81), hex(sib)), sdm)
        assertEquals(4004, reading(round(2_000))!!.primary!!.tac)
    }

    /** A log begun later has the cell in its rounds. */
    @Test
    fun aRoundTellsOfACellHeardBefore() {
        hear(500, "01010102000500e000c0001a")
        hear(1_000, SIB1)
        reading(round(2_000))
        assertNull(SdmDecode.nbiotHeard(1, 46, 3_000, sdm))
        val sim = reading(with(round(3_000), SdmDecode.nbiotHeardKey, SdmDecode.nbiotHeard(1, 7, 3_000, sdm)!!), SdmState())!!
        val cell = sim.primary!!
        assertEquals(listOf("901", "98", 4003, 304003L, 256), cell.run { listOf(mcc, mnc, tac, cellId, band) })
        assertEquals("Standalone", sim.diag!!.nbiot!!.operationMode)
        assertEquals(false, sim.diag!!.nbiot!!.accessBarring)
        // An item that ends with the mode, as the first ones did.
        val short = SdmItem(1_000, "901,98,4003,304003,256,Standalone".toByteArray())
        val nbiot = reading(with(round(3_000), SdmDecode.nbiotHeardKey, short), SdmState())!!.diag!!.nbiot!!
        assertEquals("Standalone", nbiot.operationMode)
        assertNull(nbiot.accessBarring)
    }

    @Test
    fun aNewTrackingAreaIsTheSameStay() {
        hear(1_000, SIB1)
        assertEquals(4003, reading(round(2_000))!!.primary!!.tac)
        hear(3_000, SIB1.replace("1f46", "1f48"))
        assertEquals(4004, reading(round(4_000))!!.primary!!.tac)
        assertEquals(4003, reading(round(2_500), sdm.copy())!!.primary!!.tac)
        assertEquals(1_000L, SdmDecode.nbiotSince(1, NOW, sdm))
    }

    /** The satellite service fell silent: its levels run out, the channel stays. */
    @Test
    fun oldLevelsAreNotShown() {
        hear(1_000, SIB1)
        fun told(age: Int) = reading(with(round(200_000), SdmDecode.ntnMetricsKey, SdmItem(age, NtnMetricsLog.item(NtnMetricsLog.Metrics(0, 229_362, -139, -23, -116, -15), 0).bytes)))!!.primary!!
        assertEquals(listOf(-139.0, -116.0, -15.0), told(12_000).run { listOf(rsrp, rssi, sinr) })
        assertEquals(listOf(null, null, null), told(119_000).run { listOf(rsrp, rssi, sinr) })
        assertEquals(229_362, told(119_000).arfcn)
        // Nothing measured yet: the zeros are no levels, the SINR's neither.
        val unmeasured = NtnMetricsLog.item(NtnMetricsLog.Metrics(0, 229_362, null, null, null, 0), 0)
        assertNull(reading(with(round(200_000), SdmDecode.ntnMetricsKey, unmeasured))!!.primary!!.sinr)
        // An item of before the counts were read has none.
        val whole = NtnMetricsLog.item(NtnMetricsLog.Metrics(0, 229_362, -139, -23, -116, -15, 318, NbiotReads(4, 132, 4, 0)), 0).bytes
        fun nbiot(age: Int, bytes: ByteArray) = reading(with(round(200_000), SdmDecode.ntnMetricsKey, SdmItem(age, bytes)))!!.diag!!.nbiot!!
        assertEquals(NbiotReads(4, 132, 4, 0), nbiot(12_000, whole).reads)
        assertNull(nbiot(12_000, whole.copyOf(12)).reads)
        assertEquals(-15.0, nbiot(12_000, whole.copyOf(12)).snr!!, 0.0)
    }

    /** An MCC digit of 15, and seven networks where six are the most. */
    @Test
    fun aGarbledSib1NamesNoCell() {
        for (garbled in listOf(SIB1.replace("405550c8", "405550f8"), SIB1.replace("405550c8", "40555cc8"))) {
            assertNotEquals(SIB1, garbled)
            hear(1_000, garbled)
            assertNull(reading(round(2_000))!!.primary)
        }
    }

    /** What Android had of the cell's level: RSRP −137 dBm, RSRQ −20 dB, SNR −1 dB, and −124, −12, 0. */
    @Test
    fun theLevelIsAndroids() {
        fun withLevel(at: Long, level: SdmItem?): SdmRaw {
            val sim = round(at).sims.single()
            return SdmRaw(at, 900, listOf(SdmSimRaw(sim.slot, sim.subscriptionId, sim.carrier, sim.known, sim.items + listOfNotNull(level?.let { SdmDecode.androidLevelKey to it }))))
        }
        // Off NB-IoT the item says nothing.
        assertNull(SdmDecode.nbiotSince(1, NOW, sdm))
        assertNull(reading(withLevel(900, SdmDecode.androidLevel(0, -90, -10, 20)))!!.primary)
        message("01010203001a00405550c80a621f460094706000ff2e02701b02aca13200000000")
        assertEquals(1_000L, SdmDecode.nbiotSince(1, NOW, sdm))
        assertNull(SdmDecode.nbiotSince(0, NOW, sdm))
        val low = reading(withLevel(2_000, SdmDecode.androidLevel(300, -137, -20, -1)))!!
        assertEquals(listOf(-137.0, -20.0, -1.0), low.primary!!.run { listOf(rsrp, rsrq, sinr) })
        assertEquals(listOf(-137.0, -20.0, -1.0), low.diag!!.nbiot!!.run { listOf(rsrp, rsrq, snr) })
        val high = reading(withLevel(3_000, SdmDecode.androidLevel(300, -124, -12, 0)))!!
        assertEquals(listOf(-124.0, -12.0, 0.0), high.primary!!.run { listOf(rsrp, rsrq, sinr) })
        // The log leaves out trailing zeros.
        val trimmed = SdmDecode.androidLevel(0, -124, -12, 0)!!.bytes.copyOf(2)
        assertEquals(0.0, reading(withLevel(4_000, SdmItem(0, trimmed)))!!.primary!!.sinr!!, 0.0)
        // Android has no value: no level at all, or only that one missing.
        assertNull(SdmDecode.androidLevel(0, Int.MAX_VALUE, -12, 0))
        assertNull(reading(withLevel(5_000, SdmDecode.androidLevel(0, -124, -12, Int.MAX_VALUE)))!!.primary!!.sinr)
        // The next round without it, off the cell again.
        assertNull(reading(round(6_000))!!.primary!!.rsrp)
        for (at in listOf(7_000L, 13_000L)) reading(round(at, known = false))
        assertNull(SdmDecode.nbiotSince(1, NOW, sdm))
    }

    @Test
    fun aShortOrPartialItemIsNoMessage() {
        assertNull(SdmDecode.log(raw(byteArrayOf(1)), sdm))
        assertNull(SdmDecode.log(raw(hex("01010102000900e000c0001a")), sdm))
        assertNull(SdmDecode.log(raw(hex("02010102000500e000c0001a")), sdm))
    }

    private companion object {
        const val NOW = 100_000L

        /** [SIB1] of the next cell, 304002. */
        const val OTHER = "01010203001a00405550c80a621f460094704000ff2e02701b02aca13200000000"
        const val SIB1 = "01010203001a00405550c80a621f460094706000ff2e02701b02aca13200000000"
    }
}
