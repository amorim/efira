package com.efira.app.modem.log

import com.efira.app.modem.Rat
import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.CapabilityCombos
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/** RrcMask: RRC messages with identities replaced in their own bits. Messages built here; identities made up. */
class RrcMaskTest {
    companion object {
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

        /** A bit string builder: literal bits, or a number in a given width. */
        class Bits {
            private val bits = StringBuilder()
            fun raw(text: String) = apply { bits.append(text.filter { it == '0' || it == '1' }) }
            fun number(value: Long, count: Int) = apply { for (k in count - 1 downTo 0) bits.append(if (value shr k and 1L == 1L) '1' else '0') }
            fun digits(text: String) = apply { text.forEach { number((it - '0').toLong(), 4) } }
            fun text() = bits.toString()
            fun bytes() = ByteArray((bits.length + 7) / 8) { at -> bits.substring(at * 8, minOf(bits.length, at * 8 + 8)).padEnd(8, '0').toInt(2).toByte() }
        }

        fun lte(channel: String, pdu: ByteArray): L3Message = L3.lteRrcMessage(1, 0, 1, channel, pdu, 429, 1300)

        fun nr(channel: String, pdu: ByteArray): L3Message = L3.nrRrcMessage(1, 0, 1, channel, pdu, 522, 647328)

        /** Octets preceded by their length (under 128). */
        fun Bits.octets(bytes: ByteArray) = apply { number(bytes.size.toLong(), 8); bytes.forEach { number(it.toLong() and 0xFF, 8) } }

        /** The master's NR RRC Reconfiguration carrying an NR-DC SCG (nr-SCG): a handover to its PSCell. */
        fun secondaryGroup(pci: Int, power: Int, rnti: Int): ByteArray {
            val group = Bits()
                .raw("0 0000100").number(1, 2) // CellGroupConfig: spCellConfig; cellGroupId 1
                .raw("0 11000").number(1, 5) // SpCellConfig: servCellIndex 1, reconfigurationWithSync
                .raw("0 10") // with spCellConfigCommon
                .raw("0 100000000010").number(pci.toLong(), 10) // physCellId, ssbSubcarrierSpacing
                .raw("0 011").number(power + 60L, 7) // pos2, kHz120, ss-PBCH-BlockPower
                .number(rnti.toLong(), 16).raw("101").bytes() // newUE-Identity, ms1000
            val scg = Bits().raw("00 0 01000").octets(group).bytes() // RRCReconfiguration: secondaryCellGroup
            return Bits()
                .raw("0 0000 00 0") // c1, rrcReconfiguration
                .raw("00001 00000001 01") // extensions up to v1560
                .raw("1000 1 0 0").octets(scg).bytes() // mrdc-SecondaryCellGroupConfig: setup, nr-SCG
        }

        /** A handover from LTE to NR (MobilityFromEUTRACommand) carrying an NR reconfiguration: a new master cell. */
        fun handoverToNr(pci: Int, power: Int, rnti: Int): ByteArray {
            val group = Bits()
                .raw("0 0000100").number(0, 2) // CellGroupConfig: spCellConfig; cellGroupId 0
                .raw("0 01000") // SpCellConfig: reconfigurationWithSync
                .raw("0 10") // with spCellConfigCommon
                .raw("0 100000000010").number(pci.toLong(), 10) // physCellId, ssbSubcarrierSpacing
                .raw("0 011").number(power + 60L, 7) // pos2, kHz120, ss-PBCH-BlockPower
                .number(rnti.toLong(), 16).raw("101").bytes() // newUE-Identity, ms1000
            val nr = Bits().raw("00 0 00001 11000000").octets(group).bytes() // RRCReconfiguration: masterCellGroup, fullConfig
            return Bits()
                .raw("0 0011 01 0 00 0 0") // c1, mobilityFromEUTRACommand, transaction 1, r8, no CS fallback
                .raw("0 00 0 100").octets(nr).bytes() // handover to nr
        }

        /**
         * A handover from LTE to 3G: a Release 8 HANDOVER TO UTRAN COMMAND to UARFCN 2988 with two radio links, PSC 440 of
         * cell 0x1234567 and PSC 117. Encoded with asn1tools; the identities are made up.
         */
        fun handoverTo3g(): ByteArray = Bits()
            .raw("0 0011 01 0 00 0 0") // c1, mobilityFromEUTRACommand, transaction 1, r8, no CS fallback
            .raw("0 00 0 000") // handover to utra
            .octets(
                (
                    "f9c123abd089119a20840c483a000008423e19420002400159d81081d9100154000410cf84090088ecdd6ad487f58051e2e978154225ad0f198a1630" +
                        "69b31642866750cc3db8c066063900661329102468acf875c0660639006613291095965d64a0"
                    ).chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            ).bytes()

        /** A paging with two records: an S-TMSI and an IMSI. */
        fun paging(mmec: Int, tmsi: Long, imsi: String = "262011234567890"): ByteArray = Bits()
            .raw("0 1000 0001") // c1; pagingRecordList of two
            .raw("0 0 0").number(mmec.toLong(), 8).number(tmsi, 32).raw("0")
            .raw("0 0 1").number(imsi.length - 6L, 4).digits(imsi).raw("0").bytes()

        /** A measurement report with one neighbour whose CGI was read. */
        fun report(pci: Int, cell: Long, tac: Int): ByteArray = Bits()
            .raw("0 0001 0 000 0") // c1, measurementReport, r8, no later extensions
            .raw("0 1").number(4, 5).number(50, 7).number(20, 6) // with neighbours; measId, RSRP, RSRQ
            .raw("0 00 000") // EUTRA neighbours, one entry
            .raw("1").number(pci.toLong(), 9).raw("0 1").digits("262").raw("0").digits("01").number(cell, 28).number(tac.toLong(), 16)
            .raw("0 11").number(40, 7).number(15, 6).bytes()

        /** A NAS message carried in an information transfer. */
        fun transfer(nas: ByteArray): ByteArray = Bits().raw("0 0001 01 0 00 0 00").number(nas.size.toLong(), 8).also { bits -> nas.forEach { bits.number(it.toLong() and 0xFF, 8) } }.bytes()

        fun AsnNode.find(name: String): AsnNode? = if (this.name == name) this else children.firstNotNullOfOrNull { it.find(name) }

        /** A BIT STRING's displayed value: '0110'B, or left-aligned hex with the bit count. */
        fun AsnNode.number(): Long = value!!.let { text -> if (text.startsWith("'")) text.trim('\'', 'B').toLong(2) else text.substringBefore(" ").let { hex -> hex.toLong(16) shr (hex.length * 4 - Regex("""\((\d+) bits""").find(text)!!.groupValues[1].toInt()) } }
    }

    private val rrc = RrcMask(decoder)
    private val known = KnownIds()
    private val mask = IdMask(Random(5), known)

    private fun masked(message: L3Message): L3Message {
        assertTrue(rrc.walk(message, Learning(message.pdu, known)))
        val out = message.pdu.copyOf()
        assertTrue(rrc.walk(message, Masking(out, mask)))
        return remade(message, out).also { assertNull(leak(it)) }
    }

    private fun remade(message: L3Message, pdu: ByteArray) =
        when (message.layer) {
            L3Layer.UMTS_RRC -> L3.umtsRrcMessage(1, 0, 1, message.channel!!, pdu, null, null)
            L3Layer.NR_RRC -> nr(message.channel!!, pdu)
            else -> lte(message.channel!!, pdu)
        }

    private fun leak(message: L3Message): String? {
        val looking = Looking(message.pdu, known)
        return if (rrc.walk(message, looking)) looking.found else "does not decode"
    }

    private fun tree(message: L3Message) = decoder.decode(message)!!

    @Test
    fun aCellsOwnIdentityIsReplacedWhereItStands() {
        val sib1 = lte("BCCH-DL-SCH", "4849540d31a5e62d41d814708081844d4c00".chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        val bare = tree(masked(sib1))
        assertEquals(setOf(0xE62D41DL), known.cells)
        assertEquals(setOf(12709), known.areas)
        assertEquals(mask.cell(Rat.LTE, 0xE62D41D), bare.find("cellIdentity")!!.number())
        assertEquals(mask.area(Rat.LTE, 12709).toLong(), bare.find("trackingAreaCode")!!.number())
        // Everything else is unchanged: network, bands, the cell's whole setup.
        fun rest(node: AsnNode): String = if (node.name == "cellIdentity" || node.name == "trackingAreaCode") "" else node.name + node.value + node.children.map(::rest)
        assertEquals(rest(tree(sib1)), rest(bare))
        assertEquals("255", bare.find("mcc")!!.children.joinToString("") { it.value!! })
    }

    @Test
    fun aPagingKeepsItsPhonesApartAndNamesNone() {
        val one = tree(masked(lte("PCCH", paging(0x60, 0xD61E2AE9))))
        val again = tree(masked(lte("PCCH", paging(0x60, 0xD61E2AE9, "262029876543210"))))
        val another = tree(masked(lte("PCCH", paging(0x60, 0xD61E2AEA))))
        assertNotEquals(0xD61E2AE9, one.find("m-TMSI")!!.number())
        assertEquals(one.find("m-TMSI")!!.value, again.find("m-TMSI")!!.value)
        assertNotEquals(one.find("m-TMSI")!!.value, another.find("m-TMSI")!!.value)
        // An IMSI is zeroed entirely, network included.
        assertEquals(List(15) { "0" }, again.find("imsi")!!.children.map { it.value })
    }

    @Test
    fun aPagingsPhonesAreNotTheOnesLookedFor() {
        val message = lte("PCCH", paging(0x60, 0xD61E2AE9, "262029876543210"))
        // Learned as the UE's own: the IMSI by its digits (one field each) and the S-TMSI's TMSI.
        val own = KnownIds().also { assertTrue(rrc.walk(message, Learning(message.pdu, it))) }
        assertEquals(setOf("262029876543210"), own.digits)
        assertEquals(setOf(0xD61E2AE9L), own.temporary)
        // The way the copy learns a paging: other UEs' identities, nothing to search for.
        val paged = KnownIds().also { SignalMask(decoder, it).learn(SignalMask.Heard(QcLogRaw(1, 0, 1, L3.LTE_RRC, ByteArray(0)), message)) }
        assertTrue(paged.digits.isEmpty() && paged.temporary.isEmpty())
    }

    @Test
    fun aNeighbourIsTheOneItIsInTheReadings() {
        val bare = tree(masked(lte("UL-DCCH", report(429, 105005 * 256L + 2, 1498))))
        assertEquals(mask.code(Rat.LTE, 429).toString(), bare.find("physCellId")!!.value)
        assertEquals(mask.cell(Rat.LTE, 105005 * 256L + 2), bare.find("cellIdentity")!!.number())
        assertEquals(mask.area(Rat.LTE, 1498).toLong(), bare.find("trackingAreaCode")!!.number())
        assertEquals(listOf("50", "40"), listOf("measResultPCell", "measResult").map { bare.find(it)!!.find("rsrpResult")!!.value })
    }

    @Test
    fun nrDcsSecondaryGroupIsMaskedNotEmptied() {
        // The nr-SCG must be masked, not zeroed, or the mmWave cells are lost.
        val message = nr("DL-DCCH", secondaryGroup(955, 18, 0x4A2F))
        val group = tree(masked(message)).find("nr-SCG")!!.find("secondaryCellGroup")!!
        assertEquals(mask.code(Rat.NR, 955).toString(), group.find("physCellId")!!.value)
        assertEquals("18", group.find("ss-PBCH-BlockPower")!!.value)
        assertEquals("kHz120", group.find("ssbSubcarrierSpacing")!!.value)
        assertEquals("ms1000", group.find("t304")!!.value)
        // The masked and the original differ only in the PCI.
        fun rest(node: AsnNode): String = if (node.name == "physCellId") "" else node.name + node.value + node.children.map(::rest)
        assertEquals(rest(tree(message)), rest(tree(masked(message))))
    }

    @Test
    fun nrDcsSecondaryGroupsOwnMessageOverTheMastersIsRead() {
        // ULInformationTransferMRDC with the secondary group's RRC Reconfiguration Complete in ul-DCCH-MessageNR.
        val complete = Bits().raw("0 0001 00 0 00").bytes()
        val message = nr("UL-DCCH", Bits().raw("0 1101 0 00 1000").octets(complete).bytes())
        val inner = tree(masked(message)).find("ul-DCCH-MessageNR")!!
        assertNotNull(inner.find("rrcReconfigurationComplete"))
    }

    @Test
    fun aHandoverFromLteToNrKeepsItsNrMessage() {
        val message = lte("DL-DCCH", handoverToNr(298, 15, 0x1234))
        assertEquals("Mobility From EUTRA Command", message.name)
        val target = tree(message).find("targetRAT-MessageContainer")!!
        assertNull(target.value)
        assertEquals("298", target.find("masterCellGroup")!!.find("physCellId")!!.value)
        assertEquals("true", target.find("fullConfig")!!.value)
        // The masked and the original differ only in the PCI.
        assertEquals(mask.code(Rat.NR, 298).toString(), tree(masked(message)).find("physCellId")!!.value)
        fun rest(node: AsnNode): String = if (node.name == "physCellId") "" else node.name + node.value + node.children.map(::rest)
        assertEquals(rest(tree(message)), rest(tree(masked(message))))
        // A container cut short stays octets.
        val cut = Bits().raw("0 0011 01 0 00 0 0 0 00 0 100").octets(byteArrayOf(0x01, 0xC0.toByte())).bytes()
        assertEquals("01c0", tree(lte("DL-DCCH", cut)).find("targetRAT-MessageContainer")!!.value)
    }

    @Test
    fun aHandoverFromLteTo3gKeepsItsCommand() {
        val message = lte("DL-DCCH", handoverTo3g())
        val target = tree(message).find("targetRAT-MessageContainer")!!
        assertNull(target.value)
        assertEquals("2988", target.find("uarfcn-DL")!!.value)
        fun links(node: AsnNode) = node.find("dl-InformationPerRL-List")!!.children
        assertEquals(listOf("440", "117"), links(target).map { it.find("primaryScramblingCode")!!.value })
        assertEquals(0x1234567L, links(target)[0].find("cell-id")!!.number())
        // The cells get stand-ins, the phone's numbers in the 3G network go; the carrier and the rest stay.
        val copy = tree(masked(message))
        assertEquals(listOf(440, 117).map { mask.code(Rat.WCDMA, it).toString() }, links(copy).map { it.find("primaryScramblingCode")!!.value })
        assertNotEquals(0x1234567L, links(copy)[0].find("cell-id")!!.number())
        for (name in listOf("s-RNTI-2", "new-H-RNTI", "newPrimary-E-RNTI")) assertEquals(name, 0L, copy.find(name)!!.number())
        assertEquals("0", copy.find("scramblingCode")!!.value)
        val identities = setOf("primaryScramblingCode", "cell-id", "srnc-Identity", "s-RNTI-2", "new-H-RNTI", "newPrimary-E-RNTI", "scramblingCode")
        fun rest(node: AsnNode): String = if (node.name in identities) "" else node.name + node.value + node.children.map(::rest)
        assertEquals(rest(tree(message)), rest(copy))
    }

    @Test
    fun whatIsCarriedInsideIsMaskedItself() {
        // A ciphered NAS message keeps its header.
        val ciphered = tree(masked(lte("DL-DCCH", transfer(byteArrayOf(0x27, 1, 2, 3, 4, 5, 6, 7))))).find("dedicatedInfoNAS")!!
        assertEquals("integrity protected and ciphered", ciphered.find("securityHeaderType")!!.value)
        assertEquals("00000000", ciphered.find("messageAuthenticationCode")!!.value)
        assertEquals("5", ciphered.find("sequenceNumber")!!.value)
        assertEquals("0000", ciphered.find("ciphered")!!.value)
        // Bytes that are not a message are zeroed.
        assertEquals("00000000", tree(masked(lte("DL-DCCH", transfer(byteArrayOf(0x55, 1, 2, 3))))).find("dedicatedInfoNAS")!!.value)
        // So are bytes past the message's end.
        val longer = lte("DL-DCCH", transfer(byteArrayOf(0x55, 1)) + byteArrayOf(0x55, 0x66))
        assertEquals(listOf<Byte>(0, 0), masked(longer).pdu.takeLast(2))
    }

    @Test
    fun aMessageOf3gIsMaskedAsLtesAre() {
        fun umts(channel: String, hex: String) = L3.umtsRrcMessage(1, 0, 1, channel, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), null, null)
        fun names(node: AsnNode): String = node.name + node.children.map(::names)
        // An initial direct transfer carrying a CM service request by IMSI; a connection request by IMSI too.
        val message = umts("UL-DCCH", "14000000782920881a98cd104148808192a3b4c7c8")
        val after = tree(masked(message))
        assertEquals(names(tree(message)), names(after))
        assertEquals(tree(message).find("cmServiceType")!!.value, after.find("cmServiceType")!!.value)
        assertEquals("IMSI", after.find("mobileIdentity")!!.find("type")!!.value)
        assertEquals(setOf('0'), after.find("digits")!!.value!!.toSet())
        val request = tree(masked(umts("UL-CCCH", "20900101012345678900")))
        assertEquals(List(15) { "0" }, request.find("imsi")!!.children.map { it.value })
        assertEquals("originatingConversationalCall", request.find("establishmentCause")!!.value)
        val rules = listOf("lac" to Rule.LOCATION_AREA, "srnc-Identity" to Rule.RNC, "cellIdentity" to Rule.CELL_3G, "tmsi-GSM-MAP" to Rule.TMSI, "rac" to Rule.ZERO, "ura-Identity" to Rule.ZERO, "somethingNew" to Rule.ZERO)
        for ((name, rule) in rules) assertEquals(name, rule, RrcRules.bits(RrcRules.Side.UMTS, name, 16))
        // The times of a position and of a measurement (UTCTime, 7 bits a character).
        for (name in listOf("locationTimeStamp", "timestamp")) assertEquals(name, Rule.ZERO, RrcRules.bits(RrcRules.Side.UMTS, name, 91))
        fun integer(name: String, maximum: Long) = RrcRules.integer(RrcRules.Side.UMTS, name, 0, maximum, 5)
        assertEquals(listOf(Rule.UMTS_CODE, Rule.ZERO, Rule.ZERO, Rule.ZERO, Rule.KEEP), listOf(integer("primaryScramblingCode", 511), integer("scramblingCode", 16777215), integer("ncc", 7), integer("latitude", 8388607), integer("channelisationCode", 511)))
        assertEquals(Rule.LOCATION_AREA, RrcRules.octets(RrcRules.Side.UMTS, "cn-CommonGSM-MAP-NAS-SysInfo", 16))
    }

    @Test
    fun aMessageThatDoesNotDecodeIsNotMasked() {
        val cut = transfer(byteArrayOf(0x27, 1, 2, 3)).copyOf(4)
        for (bytes in listOf(cut, ByteArray(0))) {
            val out = bytes.copyOf()
            assertFalse(rrc.walk(lte("DL-DCCH", bytes), Masking(out, mask)))
            assertTrue(out.contentEquals(bytes))
        }
    }

    @Test
    fun whatIsLeftInIsFound() {
        val report = lte("UL-DCCH", report(429, 105005 * 256L + 2, 1498))
        rrc.walk(report, Learning(report.pdu, known))
        assertNotNull(leak(report))
        assertNotNull(leak(lte("DL-DCCH", transfer(byteArrayOf(0x27, 1, 2, 3, 4, 5, 6)))))
        assertNotNull(leak(lte("PCCH", paging(1, 2))))
    }

    @Test
    fun theTemporaryNumbersOfOnePhoneStayOnePhones() {
        // 5G: the whole 5G-S-TMSI of a paging and the two parts an RRC setup carries.
        val whole = 0x8812F368A431
        val bare = mask.amfTmsi(whole, 48)
        assertEquals(bare and ((1L shl 39) - 1), mask.amfTmsi(whole and ((1L shl 39) - 1), 39))
        assertEquals(bare ushr 39, mask.amf(whole ushr 39 shl 7, 16) ushr 7)
        // The 24-bit AMF identifier ends with the same AMF set and pointer.
        assertEquals(bare ushr 32, mask.amf(0x010000L or (whole ushr 32), 24) and 0xFFFF)
        assertNotEquals(whole, bare)
    }

    @Test
    fun aCapabilityInFragmentsIsGoneThroughWhereEachFragmentIs() {
        // An SM8850's EN-DC capability (21 059 octets: a 16K fragment, then the rest) in LTE UE Capability
        // Information: masked as a whole, same combinations after, fragment lengths in place.
        val hex = javaClass.getResourceAsStream("/modem/capability/xiaomi17u_lte_endc_capability.hex")!!.bufferedReader().readText().trim()
        val message = lte("UL-DCCH", ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        val bare = masked(message)
        assertEquals(message.pdu.size, bare.pdu.size)
        fun combos(of: L3Message) = CapabilityCombos.of(tree(of))!!.endc!!.map { it.notation + "/" + it.uplink }
        assertEquals(combos(message), combos(bare))
        assertTrue(combos(bare).isNotEmpty())
    }

    @Test
    fun theRulesGoByNameAndBounds() {
        fun rule(name: String, minimum: Long, maximum: Long, value: Long = 7) = RrcRules.integer(RrcRules.Side.LTE, RrcMask.bare(name), minimum, maximum, value)
        assertEquals(Rule.LTE_CODE, rule("physCellId-r10", 0, 503))
        assertEquals(Rule.NR_CODE, rule("pci-r15", 0, 1007))
        assertEquals(Rule.LTE_CODE, rule("nPUSCH-Identity-r11", 0, 509))
        assertEquals(Rule.ZERO, rule("nPUSCH-Identity-r11", 0, 509, 505))
        assertEquals(Rule.NR_CODE, rule("scramblingID0", 0, 65535, 386))
        assertEquals(Rule.ZERO, rule("pdcch-DMRS-ScramblingID", 0, 65535, 58336))
        for (name in listOf("rootSequenceIndex", "l839", "ranac", "ran-AreaCodeList-r15", "timeInfoUTC-r11", "imsi", "positionX-r17", "t-Service-r17")) assertEquals(name, Rule.ZERO, rule(name, 0, 255))
        for (name in listOf("mcc", "carrierFreq", "rsrpResult", "bandNR", "q-RxLevMin", "measId", "newUE-Identity")) assertEquals(name, Rule.KEEP, rule(name, 0, 255))
        fun bits(name: String, count: Int) = RrcRules.bits(RrcRules.Side.LTE, RrcMask.bare(name), count)
        for (name in listOf("csg-Identity", "shortMAC-I", "absoluteTimeInfo-r10", "nid-r16", "somethingNew-r19")) assertEquals(name, Rule.ZERO, bits(name, 27))
        for (name in listOf("featureGroupIndicators", "frequencyDomainResources", "systemFrameNumber", "codebookSubsetRestriction-r10")) assertEquals(name, Rule.KEEP, bits(name, 32))
        assertEquals(Rule.AREA, bits("trackingAreaCode-5GC-r15", 24))
        assertTrue(bits("cellIdentity-r15", 28) == Rule.CELL && bits("ran-AreaCells-r15", 36) == Rule.CELL)
        assertFalse(bits("trackingAreaCodeList", 24) == Rule.KEEP)
    }
}
