package com.efira.app.modem

import com.efira.app.core.NrCellIdFormat
import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/** gNB ID length guessed from NCIs or read from SIB1, and NCI formatting. */
class GnbLengthsTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    @Test
    fun vodafoneGermanyShowsA22BitGnb() {
        // Serving cells of a Pixel 9 on Vodafone DE (NR SA, n1/n3/n78).
        val guess = NciSplit.guess(listOf(0x68140d3, 0x68140dd, 0x56300de, 0x86e4440d4, 0x8757080d4))!!
        assertEquals(22, guess.bits)
        assertEquals(4, guess.gnbs)
        assertFalse("four gNBs are too few", guess.sure)
    }

    @Test
    fun aKnownNetworkIsSplitFromItsFirstCell() {
        assertEquals(28, GnbLengths.bits("262", "01", emptyMap()))
        assertEquals("an MNC without its zero", 28, GnbLengths.bits("262", "1", emptyMap()))
        assertEquals(22, GnbLengths.bits("262", "03", emptyMap()))
        assertEquals(26, GnbLengths.bits("310", "410", emptyMap()))
        assertEquals(24, GnbLengths.bits("310", "260", emptyMap()))
        assertEquals(NciSplit.DEFAULT, GnbLengths.bits("001", "01", emptyMap()))
        assertEquals(NciSplit.DEFAULT, GnbLengths.bits(null, null, emptyMap()))
        assertNull(GnbLengths.known("001", "01"))
    }

    @Test
    fun theBroadcastLengthComesFirstThenTheKnownThenASureGuess() {
        fun learned(broadcast: Int?, bits: Int, gnbs: Int) = GnbLengthInfo(broadcast, GnbGuess(bits, gnbs), gnbs)
        val sure = NciSplit.ENOUGH_GNBS
        val known = "262-01"
        assertEquals(30, GnbLengths.bits("262", "01", mapOf(known to learned(30, 22, sure))))
        assertEquals(28, GnbLengths.bits("262", "01", mapOf(known to learned(null, 22, sure))))
        val other = "001-01"
        assertEquals(30, GnbLengths.bits("001", "01", mapOf(other to learned(30, 22, sure))))
        assertEquals(22, GnbLengths.bits("001", "01", mapOf(other to learned(null, 22, sure))))
        assertEquals(NciSplit.DEFAULT, GnbLengths.bits("001", "01", mapOf(other to learned(null, 22, sure - 1))))
    }

    @Test
    fun anUnconfirmedLengthGivesWayToASureGuess() {
        assertNull(GnbLengths.known("260", "06"))
        assertEquals(28, GnbLengths.likely("260", "06"))
        assertEquals(28, GnbLengths.bits("260", "06", emptyMap()))
        assertEquals(28, GnbLengths.bits("260", "06", null, GnbGuess(22, NciSplit.ENOUGH_GNBS - 1)))
        assertEquals(22, GnbLengths.bits("260", "06", null, GnbGuess(22, NciSplit.ENOUGH_GNBS)))
        assertEquals(24, GnbLengths.bits("405", "861", emptyMap()))
    }

    @Test
    fun cellNumbersThatReachTheTopNeverShowTheLength() {
        // 22-bit gNBs with the cells 5101–5103: bit 12 is always set, only bit 13 is clear, whatever number of gNBs.
        val ncis = (0 until 100).flatMap { gnb -> (5101L..5103L).map { cell -> ((1_390_000L + gnb * 37) shl 14) or cell } }
        assertNull(NciSplit.guess(ncis))
    }

    @Test
    fun everyLengthIsFoundOnSpreadGnbs() {
        val random = Random(7)
        for (bits in NciSplit.LENGTHS) {
            // Twelve random gNBs, cells 1–3 on each.
            val ncis = (0 until 12).flatMap { random.nextLong(1, 1L shl bits).let { gnb -> (1..3).map { cell -> (gnb shl (36 - bits)) or cell.toLong() } } }
            val guess = NciSplit.guess(ncis)!!
            assertEquals("gNB of $bits bits", bits, guess.bits)
            assertTrue(guess.sure)
        }
    }

    @Test
    fun neighbouringGnbsAreNeverSurelyWrong() {
        // Consecutive gNBs (one town): constant high bits mimic the gap, but too few gNBs remain to be sure.
        // The guess may be right, unsure or missing, never surely wrong.
        val random = Random(11)
        for (bits in NciSplit.LENGTHS) repeat(50) {
            val start = random.nextLong(1, 1L shl bits - 1)
            val ncis = (0 until 8).flatMap { site -> (1..3).map { cell -> ((start + site) shl (36 - bits)) or cell.toLong() } }
            val guess = NciSplit.guess(ncis) ?: return@repeat
            if (guess.sure) assertEquals("gNB of $bits bits from $start", bits, guess.bits)
        }
    }

    @Test
    fun fewGnbsAreNotEnough() {
        // Two even gNBs: a 24-bit split looks like a 22-bit one; two gNBs prove nothing.
        val guess = NciSplit.guess(listOf((0x6814L shl 12) or 1, (0x5630L shl 12) or 2))!!
        assertFalse(guess.sure)
    }

    @Test
    fun noGapNoGuess() {
        // 28-bit gNBs whose cell IDs use the top of their 8 bits: no gap, no guess.
        val ncis = (0 until 20).flatMap { gnb -> listOf(0xd3L, 0xd4L, 0xddL, 0xdeL, 0x81L).map { ((426304L + gnb) shl 8) or it } }
        assertNull(NciSplit.guess(ncis))
        assertNull(NciSplit.guess(listOf(0x68140d3)))
    }

    @Test
    fun formatsTheNciEachWay() {
        val nci = 0x68140d3L
        assertEquals("109134035", NciSplit.format(nci, NrCellIdFormat.DECIMAL, 22))
        assertEquals("68140D3", NciSplit.format(nci, NrCellIdFormat.HEX, 22))
        assertEquals("6661 / 211", NciSplit.format(nci, NrCellIdFormat.GNB_CELL, 22))
        assertEquals("26644 / 211", NciSplit.format(nci, NrCellIdFormat.GNB_CELL, 24))
        assertEquals("426304 / 211", NciSplit.format(nci, NrCellIdFormat.GNB_CELL, 28))
        assertEquals("1A05 / D3", NciSplit.format(nci, NrCellIdFormat.GNB_CELL_HEX, 22))
    }

    @Test
    fun sib1GivesTheNciOfEachNetwork() {
        // Vodafone DE SIB1 from the Pixel (Shannon logs it without the cell's PCI and channel).
        val pdu = bytes(
            "7c80160209310080303e40158c037b00804c3001080608644504010118000042338658afc29dc1004000088a0dc8075a00004450004020d8" +
                "21140bc652b924762d0f843880378802157da800002135738658b404c07633351b69c014a271893712a6c05f0b859b2105314dcc50",
        )
        val message = L3.nrRrcMessage(1, 0, 1, "BCCH-DL-SCH", pdu, null, null)
        assertEquals("SIB1", message.name)
        val identities = NciSplit.ofSib1(decoder.decode(message)!!)
        assertEquals(1, identities.size)
        assertEquals("262", identities[0].mcc)
        assertEquals("02", identities[0].mnc)
        assertEquals(0x56300deL, identities[0].nci)
        assertNull(identities[0].gnbLength)
    }

    @Test
    fun sib1GivesTheLengthWhereTheNetworkFillsIt() {
        fun digits(name: String, value: String) = AsnNode(name, null, value.mapIndexed { index, digit -> AsnNode("[$index]", digit.toString(), emptyList()) })
        val entry = AsnNode(
            "[0]", null,
            listOf(
                AsnNode("plmn-IdentityList", null, listOf(AsnNode("[0]", null, listOf(digits("mcc", "255"), digits("mnc", "03"))))),
                AsnNode("cellIdentity", "0068140d30 (36 bits)", emptyList()),
                AsnNode("cellReservedForOperatorUse", "notReserved", emptyList()),
                AsnNode("gNB-ID-Length-r17", "26", emptyList()),
            ),
        )
        val tree = AsnNode("sib1", null, listOf(AsnNode("cellAccessRelatedInfo", null, listOf(AsnNode("plmn-IdentityInfoList", null, listOf(entry))))))
        val identity = NciSplit.ofSib1(tree).single()
        assertEquals("255", identity.mcc)
        assertEquals(0x68140d3L, identity.nci)
        assertEquals(26, identity.gnbLength)
    }

    @Test
    fun aNetworkWithoutACountryHasThatOfTheOneBefore() {
        fun digits(name: String, value: String) = AsnNode(name, null, value.mapIndexed { index, digit -> AsnNode("[$index]", digit.toString(), emptyList()) })
        fun network(mcc: String?, mnc: String) = AsnNode("[]", null, listOfNotNull(mcc?.let { digits("mcc", it) }, digits("mnc", mnc)))
        fun entry(nci: String, vararg networks: AsnNode) = AsnNode("[]", null, listOf(AsnNode("plmn-IdentityList", null, networks.toList()), AsnNode("cellIdentity", "$nci (36 bits)", emptyList())))
        val list = AsnNode("plmn-IdentityInfoList", null, listOf(entry("0068140d30", network("262", "01"), network(null, "02")), entry("0068140d40", network(null, "03"), network("232", "01"))))
        val told = NciSplit.ofSib1(AsnNode("sib1", null, listOf(list)))
        assertEquals(listOf("262-01", "262-02", "262-03", "232-01"), told.map { "${it.mcc}-${it.mnc}" })
        assertEquals(listOf(0x68140d3L, 0x68140d3L, 0x68140d4L, 0x68140d4L), told.map { it.nci })
    }

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
