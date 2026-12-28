package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.asn1.Nas
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Registration and protection per SIM and core ([NetworkTermsTracker]). */
class NetworkTermsTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val trees = java.util.IdentityHashMap<L3Message, AsnNode>()
    private val tracker = NetworkTermsTracker { message ->
        trees[message] ?: when (message.layer) {
            L3Layer.NR_MM -> Nas.nr(message.pdu)
            L3Layer.LTE_EMM -> Nas.lte(message.pdu, message.uplink)
            else -> decoder.decode(message)
        }
    }

    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
    private fun node(name: String, vararg parts: AsnNode) = AsnNode(name, null, parts.toList())
    private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun algorithms(cipher: String, integrity: String) = node("securityAlgorithmConfig", leaf("cipheringAlgorithm", cipher), leaf("integrityProtAlgorithm", integrity))

    private fun rrc(layer: L3Layer, name: String, tree: AsnNode, sim: Int = 1): Boolean {
        val message = L3Message(1, 0, sim, layer, false, "DL-DCCH", name, null, 1, 1, ByteArray(0))
        trees[message] = tree
        return tracker.on(message)
    }
    private fun nr(hex: String) = tracker.on(L3.nrNasMessage(1, 0, 1, bytes(hex), false, sm = false)!!)
    private fun lte(hex: String) = tracker.on(L3.lteNasMessage(1, 0, 1, bytes(hex), false, esm = false)!!)
    private fun of(core: CoreDomain, slot: Int = 0): NetworkTerms? = tracker.snapshot()[slot]?.get(core)

    @Test
    fun securityModeCommandsNameTheAlgorithms() {
        assertTrue(rrc(L3Layer.NR_RRC, "Security Mode Command", node("DL-DCCH-Message", algorithms("nea2", "nia2"))))
        assertTrue(rrc(L3Layer.LTE_RRC, "Security Mode Command", node("DL-DCCH-Message", algorithms("eea0", "eia1")), sim = 2))
        assertEquals(Protection(2, 2), of(CoreDomain.FIVE_GS)!!.radio)
        assertEquals(Protection(0, 1), of(CoreDomain.EPS, 1)!!.radio)
        assertNull(of(CoreDomain.EPS))
        // 5G NAS: 5G-EA2 and 5G-IA2; EPS: EEA2 and EIA1.
        assertTrue(nr("7e 00 5d 22 00 02 f0f0"))
        assertTrue(lte("07 5d 21 00 02 f0f0"))
        assertEquals(Protection(2, 2), of(CoreDomain.FIVE_GS)!!.core)
        assertEquals(Protection(2, 1), of(CoreDomain.EPS)!!.core)
        assertEquals("AES", CoreDomain.EPS.nameOf(2))
        assertNull(CoreDomain.EPS.nameOf(7))
    }

    /** 5G's command names EPS's algorithms too (IEI 0x57: EEA2, EIA1): a move to LTE sends no command of its own. */
    @Test
    fun a5gCommandNamesThemForLteToo() {
        assertTrue(nr("7e 00 5d 23 00 02 f0f0 57 21"))
        assertEquals(Protection(2, 3), of(CoreDomain.FIVE_GS)!!.core)
        assertEquals(NetworkTerms(core = Protection(2, 1)), of(CoreDomain.EPS))
        assertTrue(lte("07 49 00 5a 49"))
        assertEquals(Protection(2, 1), of(CoreDomain.EPS)!!.core)
    }

    /** A modem that encrypts its 5G NAS logs still has the command in RRC's direct transfer. */
    @Test
    fun aNasCommandInsideRrcCounts() {
        val command = AsnNode("dedicatedNAS-Message", null, Nas.nr(bytes("7e 00 5d 13 00 02 f0f0"))!!.children)
        assertTrue(rrc(L3Layer.NR_RRC, "DL Information Transfer", node("DL-DCCH-Message", command)))
        assertEquals(Protection(1, 3), of(CoreDomain.FIVE_GS)!!.core)
        assertFalse(rrc(L3Layer.NR_RRC, "DL Information Transfer", node("DL-DCCH-Message", node("dedicatedNAS-Message", leaf("ciphered", "12 34")))))
    }

    /** The second leg's algorithms are not the master's; a handover from another technology names the new ones. */
    @Test
    fun aHandoverMayNameThem() {
        rrc(L3Layer.LTE_RRC, "Security Mode Command", node("m", algorithms("eea2", "eia2")))
        assertFalse(rrc(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("m", node("nr-RadioBearerConfig1-r15", node("securityConfig", algorithms("nea0", "nia2"))))))
        assertTrue(rrc(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("m", node("securityConfigHO", node("handoverType", node("interRAT", algorithms("eea1", "eia1")))))))
        assertEquals(Protection(1, 1), of(CoreDomain.EPS)!!.radio)
        assertFalse(rrc(L3Layer.NR_RRC, "RRC Reconfiguration", node("m", node("radioBearerConfig2", node("securityConfig", algorithms("nea1", "nia1"))))))
        assertTrue(rrc(L3Layer.NR_RRC, "RRC Reconfiguration", node("m", node("radioBearerConfig", node("securityConfig", algorithms("nea2", "nia2"))))))
        assertEquals(Protection(2, 2), of(CoreDomain.FIVE_GS)!!.radio)
    }

    @Test
    fun registrationsAndTheirEnd() {
        rrc(L3Layer.NR_RRC, "Security Mode Command", node("m", algorithms("nea2", "nia2")))
        // Registration Accept: 3GPP access, equivalent PLMN 262-01, T3512 22 min.
        assertTrue(nr("7e 00 42 01 01 4a 03 62f210 5e 01 b6"))
        assertEquals(NetworkTerms(Protection(2, 2), null, RegistrationOutcome.REGISTERED, null, "22 min", listOf("262-01"), voice = false, emergency = false), of(CoreDomain.FIVE_GS))
        // The next one names neither: the timer stays, the list goes.
        assertTrue(nr("7e 00 42 01 01"))
        assertEquals(NetworkTerms(Protection(2, 2), null, RegistrationOutcome.REGISTERED, null, "22 min", emptyList(), voice = false, emergency = false), of(CoreDomain.FIVE_GS))
        // Registration Reject, cause 11.
        assertTrue(nr("7e 00 44 0b"))
        assertEquals(RegistrationOutcome.REJECTED, of(CoreDomain.FIVE_GS)!!.outcome)
        assertTrue(of(CoreDomain.FIVE_GS)!!.cause!!, of(CoreDomain.FIVE_GS)!!.cause!!.startsWith("11"))
        // Deregistered by the network: only the core's keys stay.
        assertTrue(nr("7e 00 5d 22 00 02 f0f0"))
        assertTrue(nr("7e 00 47 01"))
        assertEquals(NetworkTerms(core = Protection(2, 2), outcome = RegistrationOutcome.DEREGISTERED), of(CoreDomain.FIVE_GS))
        // The next registration goes on with them and sends no command.
        assertTrue(nr("7e 00 42 01 01"))
        assertEquals(Protection(2, 2), of(CoreDomain.FIVE_GS)!!.core)
    }

    @Test
    fun anEpsAcceptGivesTheTimer() {
        // Tracking Area Update Accept: T3412 54 min, equivalent PLMN 262-01.
        assertTrue(lte("07 49 00 5a 49 4a 03 62f210"))
        assertEquals(RegistrationOutcome.REGISTERED, of(CoreDomain.EPS)!!.outcome)
        assertEquals(listOf("262-01"), of(CoreDomain.EPS)!!.equivalent)
        assertEquals("54 min", of(CoreDomain.EPS)!!.periodic)
        // Reject, cause 15.
        assertTrue(lte("07 4b 0f"))
        assertTrue(of(CoreDomain.EPS)!!.cause!!.startsWith("15"))
    }

    /** Detach Request: from the network type 3, from the phone type 2 (bit 4: switch off) leave it registered for data. */
    @Test
    fun anImsiDetachKeepsTheEpsRegistration() {
        fun detach(type: String, uplink: Boolean) = tracker.on(L3.lteNasMessage(1, 0, 1, bytes("07 45 $type" + if (uplink) " 0b f6 62f220 0001 01 00000001" else ""), uplink, esm = false)!!)
        for ((type, uplink) in listOf("03" to false, "02" to true, "0a" to true)) {
            assertTrue(lte("07 49 00 5a 49"))
            detach(type, uplink)
            assertEquals(RegistrationOutcome.REGISTERED, of(CoreDomain.EPS)!!.outcome)
            assertEquals(RegistrationOutcome.DEREGISTERED, of(CoreDomain.UMTS_CS)!!.outcome)
        }
        for ((type, uplink) in listOf("01" to false, "02" to false, "01" to true, "03" to true, "09" to true)) {
            assertTrue(lte("07 49 00 5a 49"))
            assertTrue(detach(type, uplink))
            assertEquals(RegistrationOutcome.DEREGISTERED, of(CoreDomain.EPS)!!.outcome)
        }
    }

    private fun ways() = of(CoreDomain.EPS)!!.let { listOf(it.voice, it.emergency, it.dcnrRestricted) }

    /** EPS network feature support (IEI 0x64): octet 3 has VoPS and the emergency bearer, octet 4 restrictDCNR. */
    @Test
    fun anEpsAcceptNamesWhatTheNetworkOffers() {
        assertTrue(lte("07 49 01 5a 49 64 02 03 20"))
        assertEquals(listOf(true, true, true), ways())
        assertTrue(lte("07 49 01 5a 49 64 02 00 00"))
        assertEquals(listOf(false, false, false), ways())
        // An older network's single octet says nothing of NR; an accept without the field, nothing at all.
        assertTrue(lte("07 49 01 5a 49 64 01 01"))
        assertEquals(listOf(true, false, null), ways())
        assertTrue(lte("07 49 01 5a 49"))
        assertEquals(listOf(null, null, null), ways())
    }

    @Test
    fun aCombinedRegistrationTellsOfCsFallback() {
        fun fallback() = of(CoreDomain.EPS)!!.let { it.fallback to it.fallbackCause?.substringBefore(' ') }
        assertTrue(lte("07 49 01 5a 49"))
        assertEquals(CsFallback.YES to null, fallback())
        // A periodic update: the registration for calls stands.
        assertTrue(lte("07 49 00 5a 49"))
        assertEquals(CsFallback.YES to null, fallback())
        // Additional update result 2, then 1 (CS fallback not preferred).
        assertTrue(lte("07 49 01 5a 49 f2"))
        assertEquals(CsFallback.SMS_ONLY to null, fallback())
        assertTrue(lte("07 49 01 5a 49 f1"))
        assertEquals(CsFallback.YES to null, fallback())
        // For EPS only, EMM cause 18.
        assertTrue(lte("07 49 00 5a 49 53 12"))
        assertEquals(CsFallback.REFUSED to "18", fallback())
        assertTrue(lte("07 49 00 5a 49"))
        assertEquals(CsFallback.REFUSED to "18", fallback())
        // An attach for EPS only, as asked.
        assertTrue(lte("07 42 01 49 06 00 62f210 03e8 0003 5201c1"))
        assertEquals(CsFallback.NO to null, fallback())
        // The network ends the registration for calls alone.
        assertTrue(lte("07 49 01 5a 49"))
        assertTrue(lte("07 45 03"))
        assertEquals(CsFallback.NO to null, fallback())
        assertEquals(RegistrationOutcome.REGISTERED, of(CoreDomain.EPS)!!.outcome)
    }

    /** 5GS network feature support (IEI 0x21): IMS voice, emergency services (bits 3-4), emergency fallback (bits 5-6). */
    @Test
    fun a5gAcceptNamesWhatTheNetworkOffers() {
        fun ways() = of(CoreDomain.FIVE_GS)!!.let { it.voice to it.emergency }
        assertTrue(nr("7e 00 42 01 01 21 02 05 00"))
        assertEquals(true to true, ways())
        assertTrue(nr("7e 00 42 01 01 21 02 10 00"))
        assertEquals(false to true, ways())
        assertTrue(nr("7e 00 42 01 01 21 02 01 00"))
        assertEquals(true to false, ways())
    }

    // ── 2G and 3G: calls (CS) and data (PS) apart ──

    /** An MM or GMM message; the names are the log's own (24.008 table 9.2.1, 9.4). */
    private fun older(hex: String, uplink: Boolean = false, sim: Int = 1): Boolean {
        val pdu = bytes(hex)
        val packet = pdu[0].toInt() == 8
        val name = (if (packet) L3.GMM[pdu[1].toInt()] else L3.GSM_MM_TYPES[pdu[1].toInt()])!!
        return tracker.on(L3Message(1, 0, sim, if (packet) L3Layer.GMM else L3Layer.GSM_MM, uplink, null, name, null, null, null, pdu))
    }

    private fun umts(name: String, hex: String, channel: String = "DL-DCCH") = tracker.on(L3Message(1, 0, 1, L3Layer.UMTS_RRC, false, channel, name, null, null, null, bytes(hex)))
    private fun outcomes() = listOf(CoreDomain.GSM_CS, CoreDomain.UMTS_CS, CoreDomain.GSM_PS, CoreDomain.UMTS_PS).map { of(it)?.outcome }

    /** Location Updating Accept, LAC 1000 of 262-01. */
    private val located = "05 02 62f210 03e8"

    /** Attach Accept: [result], T3312 54 min, routing area 262-01 / 1000 / 1. */
    private fun attached(result: String, more: String = "") = "08 02 $result 49 00 62f210 03e8 01 $more"

    private val yes = RegistrationOutcome.REGISTERED
    private val no = RegistrationOutcome.REJECTED
    private val left = RegistrationOutcome.DEREGISTERED

    @Test
    fun callsAndDataRegisterApart() {
        assertTrue(older(located))
        assertEquals(listOf(yes, yes, null, null), outcomes())
        assertNull(of(CoreDomain.GSM_CS)!!.periodic)
        assertTrue(older(attached("01")))
        assertEquals(listOf(yes, yes, yes, yes), outcomes())
        assertEquals("54 min", of(CoreDomain.UMTS_PS)!!.periodic)
        assertNull(of(CoreDomain.GSM_CS)!!.periodic)
        // GPRS detach, power switched off; then the IMSI detach.
        assertTrue(older("08 05 09", uplink = true))
        assertEquals(listOf(yes, yes, left, left), outcomes())
        assertTrue(older("05 01 57 01 f0", uplink = true))
        assertEquals(listOf(left, left, left, left), outcomes())
    }

    /** In network mode I one attach does for both, and so does its periodic update. */
    @Test
    fun aCombinedAttachRegistersForBoth() {
        assertTrue(older(attached("03")))
        assertEquals(listOf(yes, yes, yes, yes), outcomes())
        assertEquals("54 min", of(CoreDomain.GSM_CS)!!.periodic)
        // Combined RA/LA updated, equivalent PLMN 262-02.
        assertTrue(older("08 09 10 49 62f210 03e8 01 4a 03 62f220"))
        assertEquals(listOf("262-02"), of(CoreDomain.GSM_CS)!!.equivalent)
        // Combined GPRS/IMSI detach.
        assertTrue(older("08 05 0b", uplink = true))
        assertEquals(listOf(left, left, left, left), outcomes())
        // For GPRS only, cause 16 (MSC temporarily not reachable).
        assertTrue(older(attached("01", "25 10")))
        assertEquals(listOf(no, no, yes, yes), outcomes())
        assertTrue(of(CoreDomain.UMTS_CS)!!.cause!!.startsWith("16"))
    }

    /** The list is the phone's, not a core's: the later accept replaces or deletes it. */
    @Test
    fun equivalentNetworksAreShared() {
        older("$located 4a 03 62f220")
        older(attached("01", "4a 03 62f230"))
        assertEquals(listOf("262-03"), of(CoreDomain.GSM_CS)!!.equivalent)
        older(located)
        assertEquals(emptyList<String>(), of(CoreDomain.GSM_PS)!!.equivalent)
    }

    @Test
    fun aRefusalForDataMayEndCallsToo() {
        // 7 (GPRS services not allowed) is about data, 11 (PLMN not allowed) about the network.
        for ((cause, calls) in listOf("07" to yes, "0e" to yes, "0a" to yes, "0b" to no, "08" to no)) {
            older(located)
            assertTrue(older("08 0b $cause 00"))
            assertEquals(cause, listOf(calls, calls, no, no), outcomes())
        }
        // Without a registration for calls there is none to end.
        older("05 01 57 01 f0", uplink = true)
        older("08 04 0b")
        assertEquals(listOf(left, left, no, no), outcomes())
        assertTrue(older("05 04 0c"))
        assertTrue(of(CoreDomain.GSM_CS)!!.cause!!.startsWith("12"))
    }

    @Test
    fun theNetworksDetach() {
        fun both() { older(located); older(attached("01")) }
        // Re-attach required; not required without a cause; IMSI unknown in HLR; PLMN not allowed; IMSI detach.
        for ((message, expected) in listOf(
            "08 05 01" to listOf(yes, left), "08 05 02" to listOf(yes, left), "08 05 02 25 02" to listOf(no, yes),
            "08 05 02 25 0b" to listOf(no, left), "08 05 03" to listOf(left, yes),
        )) {
            both()
            assertTrue(older(message))
            assertEquals(message, expected, listOf(of(CoreDomain.GSM_CS)!!.outcome, of(CoreDomain.GSM_PS)!!.outcome))
        }
    }

    /** A combined EPS registration covers calls; "EPS only" with a cause refuses them; an EPS detach is 2G's and 3G's too. */
    @Test
    fun lteRegistersForCallsAsWell() {
        older(attached("01"))
        lte("07 49 01 5a 49")
        assertEquals(listOf(yes, yes, yes, yes), outcomes())
        // Emm cause 18 (CS domain not available).
        lte("07 49 00 5a 49 53 12")
        assertEquals(listOf(no, no, yes, yes), outcomes())
        // An update of the tracking area alone says nothing of calls.
        older(located)
        lte("07 49 00 5a 49")
        assertEquals(yes, of(CoreDomain.GSM_CS)!!.outcome)
        lte("07 45 01")
        assertEquals(listOf(yes, yes, left, left), outcomes())
    }

    @Test
    fun gprsCipheringIsTakenWithThePhonesAnswer() {
        // GEA/3 asked for: not in force yet, nor after a failed authentication.
        assertFalse(older("08 12 03 00"))
        assertNull(of(CoreDomain.GSM_PS))
        assertFalse(older("08 1c 14", uplink = true))
        assertFalse(older("08 13 00", uplink = true))
        assertNull(of(CoreDomain.GSM_PS))
        older("08 12 03 00")
        older("08 12 01 00", sim = 2)
        assertTrue(older("08 13 00", uplink = true))
        assertEquals(Protection(3, null), of(CoreDomain.GSM_PS)!!.radio)
        assertNull(of(CoreDomain.GSM_PS, 1))
        // It is 2G's alone, stays with the accept and ends with the registration.
        older(attached("01"))
        assertNull(of(CoreDomain.UMTS_PS)!!.radio)
        assertEquals(Protection(3, null), of(CoreDomain.GSM_PS)!!.radio)
        older("08 0b 0a 00")
        assertNull(of(CoreDomain.GSM_PS)!!.radio)
    }

    @Test
    fun gsmCipheringIsForCalls() {
        fun command(hex: String) = tracker.on(L3Message(1, 0, 1, L3Layer.GSM_RR, false, null, "Ciphering Mode Command", null, null, null, bytes(hex)))
        assertTrue(command("06 35 05"))
        assertEquals(Protection(3, null), of(CoreDomain.GSM_CS)!!.radio)
        assertNull(of(CoreDomain.UMTS_CS))
        assertTrue(command("06 35 00"))
        assertEquals(Protection(0, null), of(CoreDomain.GSM_CS)!!.radio)
    }

    /** A 2G channel starts unciphered: accepted on it without a command, the SIM is served in the clear. */
    @Test
    fun aLocationAcceptedWithoutACommandIsUnciphered() {
        fun channel(name: String, pdu: String = "06") = tracker.on(L3Message(1, 0, 1, L3Layer.GSM_RR, false, null, name, null, null, null, bytes(pdu)))
        fun cipher() = of(CoreDomain.GSM_CS)?.radio?.ciphering
        // The channel's start was not read.
        older(located)
        assertNull(cipher())
        // A detach goes without a command in any network.
        channel("Immediate Assignment")
        older("05 01 57 01 f0", uplink = true)
        channel("Channel Release")
        assertNull(cipher())
        channel("Immediate Assignment")
        older(located)
        assertEquals(0, cipher())
        channel("Channel Release")
        channel("Immediate Assignment")
        channel("Ciphering Mode Command", "06 35 05")
        older(located)
        assertEquals(3, cipher())
        // Accepted on 3G after a 2G channel for data.
        channel("Immediate Assignment")
        rrc(L3Layer.UMTS_RRC, "RRC Connection Setup", node("m"))
        older(located)
        assertEquals(3, cipher())
    }

    /** Security Mode Commands from the air: UEA1 and UIA1, first for calls, then for data. */
    @Test
    fun a3gCommandIsForOneCore() {
        assertTrue(umts("Security Mode Command", "b7ebda948c20e00060004a308050000040003000860c7df98028"))
        assertEquals(Protection(1, 1), of(CoreDomain.UMTS_CS)!!.radio)
        assertNull(of(CoreDomain.UMTS_PS))
        assertTrue(umts("Security Mode Command", "cd4ab7750c20e00060004a3080480000400a3000a41c19d59028"))
        assertEquals(Protection(1, 1), of(CoreDomain.UMTS_PS)!!.radio)
        assertNull(of(CoreDomain.GSM_CS))
    }

    /** A command without ciphering leaves it as it was: off since the connection began, unknown where that was not read. */
    @Test
    fun a3gCommandWithoutCiphering() {
        fun command(core: String, cipher: String?) = rrc(
            L3Layer.UMTS_RRC, "Security Mode Command",
            node(
                "m", leaf("cn-DomainIdentity", core), leaf("integrityProtectionAlgorithm", "uia2"),
                *listOfNotNull(cipher?.let { node("cipheringModeCommand", leaf("startRestart", it)) }).toTypedArray(),
            ),
        )
        assertTrue(command("cs-domain", null))
        assertEquals(Protection(null, 2), of(CoreDomain.UMTS_CS)!!.radio)
        rrc(L3Layer.UMTS_RRC, "RRC Connection Setup", node("m"))
        command("cs-domain", null)
        assertEquals(Protection(0, 2), of(CoreDomain.UMTS_CS)!!.radio)
        command("cs-domain", "uea2")
        command("cs-domain", null)
        command("ps-domain", null)
        assertEquals(Protection(2, 2), of(CoreDomain.UMTS_CS)!!.radio)
        assertEquals(Protection(0, 2), of(CoreDomain.UMTS_PS)!!.radio)
        rrc(L3Layer.UMTS_RRC, "RRC Connection Release", node("m"))
        command("ps-domain", null)
        assertEquals(Protection(null, 2), of(CoreDomain.UMTS_PS)!!.radio)
    }

    @Test
    fun algorithmsAreNamedByTheCore() {
        assertEquals(listOf("None", "None", "None"), listOf(CoreDomain.GSM_CS, CoreDomain.GSM_PS, CoreDomain.UMTS_PS).map { it.nameOf(0) })
        assertEquals("A5/3", CoreDomain.GSM_CS.nameOf(3))
        assertEquals("GEA/3", CoreDomain.GSM_PS.nameOf(3))
        assertEquals("KASUMI", CoreDomain.UMTS_CS.nameOf(1))
        assertEquals("SNOW 3G", CoreDomain.UMTS_PS.nameOf(2))
        assertEquals("SNOW 3G", CoreDomain.FIVE_GS.nameOf(1))
    }
}
