package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.CapabilityCombos
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmRaw
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Capability bands from signalling. The UE side is the Pixel 9's real UE Capability Information (CapabilityCombosTest);
 * the network enquiries are UPER-encoded from 36.331 / 38.331.
 */
class CapabilityBandsTest {
    /** What the Shannon decoder keeps between readings and packets: each test its own. */
    private val sdm = SdmState()

    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun enquiry(layer: L3Layer, hex: String, sim: Int = 1) =
        L3Message(1, 0, sim, layer, false, "DL-DCCH", "UE Capability Enquiry", null, null, null, hex(hex), "DL-DCCH-Message")

    private fun capability(): L3Message {
        val text = javaClass.getResourceAsStream("/modem/capability/pixel9_nr_ue_capability.hex")!!.bufferedReader().readText().trim()
        return L3Message(2, 0, 1, L3Layer.NR_RRC, true, "UL-DCCH", "UE Capability Information", null, null, null, hex(text), "UL-DCCH-Message")
    }

    @Test
    fun thePhoneReportsEveryLteBandAndTheAskedNrOnes() {
        val tracker = CapabilityBandsTracker(decoder::decode)
        assertTrue(tracker.on(capability()))
        val bands = tracker.snapshot().getValue(0)
        // 30 LTE bands; the last three are 64 in supportedBandListEUTRA and listed in the -v9e0 extension.
        assertEquals(
            listOf(1, 2, 3, 4, 5, 7, 8, 12, 13, 14, 17, 18, 19, 20, 21, 25, 26, 28, 29, 30, 32, 38, 39, 40, 41, 42, 48, 66, 71, 75),
            bands.reportedLte,
        )
        assertEquals(listOf(3, 28, 78), bands.reportedNr)
        assertEquals(mapOf(3 to 23.0, 28 to 23.0, 78 to 26.0), bands.nrMaxPower)
        assertNull(bands.requestedLte)
        // A repeat changes nothing.
        assertFalse(tracker.on(capability()))
    }

    /**
     * Shannon sends LTE RRC messages too long for one packet under LTE 0x54, in fragments the helper joins; the LTE UE
     * Capability Information never comes under 0x52. Input: the Pixel 9's UE-EUTRA-Capability wrapped in an LTE
     * UL-DCCH message.
     */
    @Test
    fun aShannonLongLteMessageIsThePhonesCapability() {
        val pdu = hex(javaClass.getResourceAsStream("/modem/capability/pixel9_lte_ue_capability.hex")!!.bufferedReader().readText().trim())
        // Fragment 1 of 1, message id 7, UL-DCCH (4), uplink (1), length.
        val payload = byteArrayOf(1, 1, 7, 4, 1, (pdu.size and 0xFF).toByte(), (pdu.size shr 8).toByte()) + pdu
        val message = SdmDecode.log(QcLogRaw(5, 1_000, 1, SdmRaw.signalCode(0x02, 0x54), payload), sdm) as L3Message
        assertEquals(L3Layer.LTE_RRC, message.layer)
        assertEquals("UE Capability Information", message.name)
        assertEquals(true, message.uplink)
        val tracker = CapabilityBandsTracker(decoder::decode)
        assertTrue(tracker.on(message))
        assertEquals(30, tracker.snapshot().getValue(0).reportedLte!!.size)
        assertEquals(listOf(66, 71, 75), tracker.snapshot().getValue(0).reportedLte!!.takeLast(3))
        // On older modems 0x54 carries the RRC version: no message.
        assertNull(SdmDecode.log(QcLogRaw(6, 1_000, 1, SdmRaw.signalCode(0x02, 0x54), byteArrayOf(1)), sdm))
    }

    @Test
    fun anLteEnquiryNamesLteAndEnDcBands() {
        val tracker = CapabilityBandsTracker(decoder::decode)
        assertTrue(tracker.on(enquiry(L3Layer.LTE_RRC, "3a28195cc0008184c160d00c00001006027000a00dc04d00")))
        val bands = tracker.snapshot().getValue(0)
        assertEquals(listOf(1, 3, 7, 20), bands.requestedLte)
        assertEquals(listOf(3, 28, 78), bands.requestedNr)
        assertNull(bands.reportedLte)
    }

    @Test
    fun anEnquiryWithoutBandsIsNoFilterForWhatItAsks() {
        val tracker = CapabilityBandsTracker(decoder::decode)
        tracker.on(enquiry(L3Layer.LTE_RRC, "3a28195cc0008184c160d00c00001006027000a00dc04d00"))
        // LTE only, no bands: the LTE filter clears, NR keeps the previous enquiry's bands.
        assertTrue(tracker.on(enquiry(L3Layer.LTE_RRC, "3c0000")))
        val bands = tracker.snapshot().getValue(0)
        assertEquals(emptyList<Int>(), bands.requestedLte)
        assertEquals(listOf(3, 28, 78), bands.requestedNr)
    }

    @Test
    fun anNrEnquiryNamesEachTechnologysFilter() {
        val tracker = CapabilityBandsTracker(decoder::decode)
        assertTrue(tracker.on(enquiry(L3Layer.NR_RRC, "320a01a003006e0268140a0806102130", sim = 2)))
        val bands = tracker.snapshot()
        assertNull(bands[0])
        assertEquals(listOf(3, 20), bands.getValue(1).requestedLte)
        assertEquals(listOf(28, 78), bands.getValue(1).requestedNr)
    }

    /** NR and EN-DC combinations hold the bands the network asked about; LTE's list every band as a single carrier too. */
    @Test
    fun theCombinationsNameTheirOwnBands() {
        val tracker = CapabilityBandsTracker(decoder::decode)
        tracker.on(capability())
        val bands = tracker.snapshot().getValue(0)
        assertEquals(bands.reportedLte, bands.comboLte)
        assertEquals(listOf(3, 28, 78), bands.comboNr)
        assertEquals(listOf(1, 3, 7, 20), bands.comboEndcLte)
        assertEquals(listOf(3, 28, 78), bands.comboEndcNr)
        // The same bands as in the lists of combinations.
        val overview = CapabilityCombos.of(decoder.decode(capability())!!)!!
        assertEquals(overview.lte!!.flatMap { it.bands }.map { it.band }.distinct().sorted(), bands.comboLte)
        assertEquals(overview.nrca!!.flatMap { it.bands }.map { it.band }.distinct().sorted(), bands.comboNr)
    }

    private fun node(name: String, vararg children: AsnNode, value: String? = null) = AsnNode(name, value, children.toList())

    /** An answer with NR alone: n8, n28 and n78 supported, combinations of [combined] only. */
    private fun nrAnswer(vararg combined: Int): AsnNode {
        val supported = listOf(8, 28, 78).map { node("[]", node("bandNR", value = "$it")) }.toTypedArray()
        val lists = combined.map { band ->
            node("[]", node("bandList", node("[0]", node("nr", node("bandNR", value = "$band"), node("ca-BandwidthClassDL-NR", value = "a")))), node("featureSetCombination", value = "0"))
        }.toTypedArray()
        val rf = if (combined.isEmpty()) node("rf-Parameters", node("supportedBandListNR", *supported))
        else node("rf-Parameters", node("supportedBandListNR", *supported), node("supportedBandCombinationList", *lists))
        return node("UL-DCCH-Message", node("[0]", node("rat-Type", value = "nr"), node("ue-CapabilityRAT-Container", rf)))
    }

    @Test
    fun aBandSwitchedOffLeavesTheCombinationsButNotTheReportedBands() {
        var answer = nrAnswer(8, 28, 78)
        val tracker = CapabilityBandsTracker { answer }
        tracker.on(capability())
        assertEquals(listOf(8, 28, 78), tracker.snapshot().getValue(0).comboNr)
        answer = nrAnswer(8)
        assertTrue(tracker.on(capability()))
        val bands = tracker.snapshot().getValue(0)
        assertEquals(listOf(8, 28, 78), bands.reportedNr)
        assertEquals(listOf(8), bands.comboNr)
        // Not in this answer: not known.
        assertNull(bands.comboLte)
        assertNull(bands.comboEndcNr)
        // An answer without the list has no combinations: the earlier ones don't stay.
        answer = nrAnswer()
        assertTrue(tracker.on(capability()))
        assertEquals(emptyList<Int>(), tracker.snapshot().getValue(0).comboNr)
    }
}
