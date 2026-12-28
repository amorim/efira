package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What cells broadcast about using them ([CellRulesTracker]), from decoded system information. */
class CellRulesTest {
    private val trees = java.util.IdentityHashMap<L3Message, AsnNode>()
    private val tracker = CellRulesTracker { trees[it] }

    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
    private fun node(name: String, vararg parts: AsnNode) = AsnNode(name, null, parts.toList())
    private fun digits(name: String, text: String) = AsnNode(name, null, text.map { leaf("[]", it.toString()) })
    private fun plmn(mcc: String?, mnc: String) = AsnNode("plmn-Identity", null, listOfNotNull(mcc?.let { digits("mcc", it) }, digits("mnc", mnc)))

    private fun on(layer: L3Layer, name: String, tree: AsnNode, at: Long = 0, sim: Int = 1, arfcn: Int? = 100, pci: Int? = 179, facts: List<MessageFact> = emptyList()): Boolean {
        val message = L3Message(1, at, sim, layer, false, "BCCH-DL-SCH", name, null, pci, arfcn, ByteArray(0))
        trees[message] = tree
        return tracker.on(message, facts)
    }

    private fun lteSib1(cell: Long, vararg more: AsnNode, minimum: Int = -64) = node(
        "BCCH-DL-SCH-Message",
        node(
            "systemInformationBlockType1",
            node(
                "cellAccessRelatedInfo",
                node("plmn-IdentityList", node("[0]", plmn("262", "02")), node("[1]", plmn(null, "42"))),
                leaf("cellIdentity", "'" + java.lang.Long.toBinaryString(cell).padStart(28, '0') + "'B"),
            ),
            node("cellSelectionInfo", leaf("q-RxLevMin", "$minimum")), *more,
        ),
    )

    private fun nrSib1(nci: Long, selection: Int = -62) = node(
        "sib1",
        node("cellSelectionInfo", leaf("q-RxLevMin", "$selection"), leaf("q-QualMin", "-20")),
        node(
            "cellAccessRelatedInfo",
            node("plmn-IdentityInfoList", node("[0]", node("plmn-IdentityList", node("[0]", digits("mcc", "262"), digits("mnc", "02"))), leaf("cellIdentity", "%010x (36 bits)".format(nci shl 4)))),
        ),
        node("servingCellConfigCommon", node("uplinkConfigCommon", node("frequencyInfoUL", leaf("p-Max", "23"))), leaf("ss-PBCH-BlockPower", "18")),
    )

    private fun lteCell(id: Long, mnc: String = "02") = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", mnc, 1, id, pci = 179, arfcn = 100)
    private fun of(cell: RadioCell): CellRules? = tracker.snapshot()[CellRulesTracker.keyOf(cell)!!]

    /** SIB2 has an entry per network of SIB1, in its order. */
    @Test
    fun anLteCellOffersNrToEachNetworkApart() {
        on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(7))
        assertNull(of(lteCell(7))!!.endc)
        val offers = node("plmn-InfoList-r15", node("[0]"), node("[1]", leaf("upperLayerIndication-r15", "true")))
        assertTrue(on(L3Layer.LTE_RRC, "System Information", node("m", node("sib2", offers)), at = 100))
        assertEquals(listOf(false, true), listOf("02", "42").map { of(lteCell(7, it))!!.endc })
        assertFalse(on(L3Layer.LTE_RRC, "System Information", node("m", node("sib2", offers)), at = 200))
    }

    @Test
    fun lteBroadcastsGiveLevelsPowersAndThresholds() {
        assertTrue(on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(53500691, leaf("p-Max", "23"), node("x", leaf("q-QualMin-r9", "-18")))))
        val sib2 = node("sib2", node("pdsch-ConfigCommon", leaf("referenceSignalPower", "15")))
        assertTrue(on(L3Layer.LTE_RRC, "System Information", node("m", sib2), at = 200, facts = listOf(MessageFact(FactKind.REFERENCE_POWER, "15"), MessageFact(FactKind.BARRING_DATA, "50"))))
        val sib3 = node("sib3", node("cellReselectionServingFreqInfo", leaf("s-NonIntraSearch", "5")), node("intraFreqCellReselectionInfo", leaf("q-RxLevMin", "-60"), leaf("s-IntraSearch", "29")))
        assertTrue(on(L3Layer.LTE_RRC, "System Information", node("m", sib3), at = 400))
        val rules = of(lteCell(53500691))!!
        // The cell's own minimum, not the one SIB3 has for its neighbours.
        assertEquals(CellRules(true, -128, -18, 23, 15, true, 58, 10, listOf(MessageFact(FactKind.BARRING_DATA, "50")), listOf("262-02", "262-42"), endc = false), rules)
        assertEquals(-70, rules.searchOwnBelow)
        assertEquals(-118, rules.searchOthersBelow)
        assertEquals(50.0, rules.margin(-78.0)!!, 0.0)
        assertEquals(93.0, rules.pathLoss(-78.0)!!, 0.0)
        assertNull(rules.margin(null))
        // A network sharing the cell finds it too; a repeat is no news.
        assertEquals(rules, of(lteCell(53500691, "42")))
        assertFalse(on(L3Layer.LTE_RRC, "System Information", node("m", sib3), at = 500))
    }

    @Test
    fun release9ThresholdsReplaceTheFirstOnes() {
        on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(1))
        val sib3 = node(
            "sib3", node("cellReselectionServingFreqInfo", leaf("s-NonIntraSearch", "5")), node("intraFreqCellReselectionInfo", leaf("s-IntraSearch", "29")),
            node("s-IntraSearch-v920", leaf("s-IntraSearchP-r9", "31"), leaf("s-IntraSearchQ-r9", "3")), node("s-NonIntraSearch-v920", leaf("s-NonIntraSearchP-r9", "7"), leaf("s-NonIntraSearchQ-r9", "4")),
        )
        on(L3Layer.LTE_RRC, "System Information", node("m", sib3))
        assertEquals(listOf(62, 14), of(lteCell(1))!!.let { listOf(it.searchOwn, it.searchOthers) })
    }

    @Test
    fun lteTddFrameComesFromSib1() {
        fun frame(cell: Long, vararg more: AsnNode): LteTdd? {
            on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(cell, *more))
            return of(lteCell(cell))!!.tdd
        }
        fun first(assignment: String, special: String) = node("tdd-Config", leaf("subframeAssignment", assignment), leaf("specialSubframePatterns", special))
        assertNull(frame(1))
        val usual = frame(2, first("sa2", "ssp7"))!!
        assertEquals(LteTdd(2, 7), usual)
        assertEquals(listOf("sa2", "ssp7", "DSUDDDSUDD"), listOf(usual.configName, usual.specialName, usual.subframes))
        // The later fields stand deep in the extensions and replace the first one.
        val release11 = node("nonCriticalExtension", node("tdd-Config-v1130", leaf("specialSubframePatterns-v1130", "ssp9")))
        assertEquals(LteTdd(2, 9), frame(3, first("sa2", "ssp5"), release11))
        val release14 = node("nonCriticalExtension", node("tdd-Config-v1450", leaf("specialSubframePatterns-v1450", "ssp10-CRS-LessDwPTS")))
        assertEquals(LteTdd(1, 10), frame(4, first("sa1", "ssp5"), release14))
        assertNull(frame(5, first("sa7", "ssp7")))
        // Switch-point periodicity, 36.211 table 4.2-2.
        assertEquals(listOf(5, 5, 5, 10, 10, 10, 5), (0..6).map { LteTdd(it, null).periodMs })
    }

    @Test
    fun systemInformationBelongsToTheCellReadJustBefore() {
        val sib2 = node("m", node("sib2", leaf("referenceSignalPower", "15")))
        // No SIB1 yet, another cell's, another SIM's, or one too long ago.
        assertFalse(on(L3Layer.LTE_RRC, "System Information", sib2))
        on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(1))
        assertFalse(on(L3Layer.LTE_RRC, "System Information", sib2, pci = 180))
        assertFalse(on(L3Layer.LTE_RRC, "System Information", sib2, sim = 2))
        assertFalse(on(L3Layer.LTE_RRC, "System Information", sib2, at = 60_000))
        assertNull(of(lteCell(1))!!.referencePower)
        // A log that names no cells (Shannon).
        on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(2), at = 61_000, arfcn = null, pci = null)
        assertTrue(on(L3Layer.LTE_RRC, "System Information", sib2, at = 61_100, arfcn = null, pci = null))
        assertEquals(15, of(lteCell(2))!!.referencePower)
    }

    @Test
    fun nrTakesThemFromSib1AndSib2() {
        val cell = RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", 48043, 36197023965, pci = 586, arfcn = 372750)
        assertTrue(on(L3Layer.NR_RRC, "SIB1", nrSib1(36197023965), arfcn = 372750, pci = 586))
        // SIB2 not read: unknown, not "always".
        assertEquals(CellRules(true, -124, -20, 23, 18, barring = emptyList(), networks = listOf("262-02")), of(cell))
        val sib2 = node("SIB2", node("cellReselectionServingFreqInfo", leaf("s-NonIntraSearchP", "8")), node("intraFreqCellReselectionInfo", leaf("q-RxLevMin", "-62")))
        assertTrue(on(L3Layer.NR_RRC, "SIB2", sib2, at = 100, arfcn = 372750, pci = 586))
        assertEquals(CellRules(true, -124, -20, 23, 18, true, null, 16, emptyList(), listOf("262-02")), of(cell))
        assertEquals(-108, of(cell)!!.searchOthersBelow)
    }

    /** A handover brings the target's SIB1; the message itself came on the source cell. */
    @Test
    fun aHandoversSib1IsItsTargets() {
        on(L3Layer.NR_RRC, "SIB1", nrSib1(1), arfcn = 372750, pci = 586)
        assertTrue(on(L3Layer.NR_RRC, "RRC Reconfiguration", node("DL-DCCH-Message", node("dedicatedSIB1-Delivery", nrSib1(2, selection = -58))), at = 50, arfcn = 372750, pci = 586))
        val target = of(RadioCell(Rat.NR, CellRole.PRIMARY, "262", "2", cellId = 2))!!
        assertEquals(-116, target.minLevel)
        assertNull(target.barring)
        // What follows is of neither until a SIB1 is read again.
        val sib2 = node("SIB2", node("cellReselectionServingFreqInfo", leaf("s-NonIntraSearchP", "8")))
        assertFalse(on(L3Layer.NR_RRC, "SIB2", sib2, at = 100, arfcn = 372750, pci = 586))
    }

    @Test
    fun onlyTheCellsWithNewsAreTold() {
        on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(1))
        on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(2))
        // Two networks share each cell.
        assertEquals(4, tracker.changes().size)
        assertTrue(tracker.changes().isEmpty())
        assertFalse(on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(1)))
        assertTrue(on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(2, minimum = -60)))
        assertEquals(setOf("LTE/262-2/2", "LTE/262-42/2"), tracker.changes().keys)
        assertEquals(4, tracker.snapshot().size)
    }

    @Test
    fun aLongTripForgetsTheOldestCellsOnly() {
        for (cell in 1L..1000L) on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(cell))
        // The first cell again: it is no longer among the oldest.
        on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(1))
        for (cell in 1001L..1100L) on(L3Layer.LTE_RRC, "System Information Block Type 1", lteSib1(cell))
        assertEquals(2000, tracker.snapshot().size)
        assertNull(of(lteCell(2)))
        for (cell in listOf(1L, 102L, 1100L)) assertEquals(-128, of(lteCell(cell))!!.minLevel)
    }

    /** From the bytes, through the app's own decoder. */
    @Test
    fun readsWhatTheDecoderWrites() {
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val real = CellRulesTracker { trees[it] ?: decoder.decode(it) }
        val sib1 = L3Message(1, 0, 1, L3Layer.LTE_RRC, false, "BCCH-DL-SCH", "System Information Block Type 1", null, 51, 1500, ByteArray(0)).also { trees[it] = lteSib1(7) }
        assertTrue(real.on(sib1, emptyList()))
        fun system(hex: String) = L3.lteRrcMessage(2, 10, 1, "BCCH-DL-SCH", hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), 51, 1500)
        assertTrue(real.on(system("00000c61bf8c92c0d4165a000000100481ab155596dcc00c"), emptyList()))
        val rules = real.snapshot().getValue(CellRulesTracker.keyOf(lteCell(7))!!)
        assertTrue("${rules.referencePower}", rules.referencePower in -60..50)
        assertEquals(emptyList<MessageFact>(), rules.barring)
        assertFalse(rules.idle)
        assertTrue(real.on(system("000440e81148"), emptyList()))
        assertTrue(real.snapshot().getValue(CellRulesTracker.keyOf(lteCell(7))!!).idle)
    }

    @Test
    fun aCellWithoutItsIdentityHasNoKey() {
        assertNull(CellRulesTracker.keyOf(RadioCell(Rat.NR, CellRole.SECONDARY, pci = 394, arfcn = 156510)))
        assertNull(CellRulesTracker.keyOf(RadioCell(Rat.WCDMA, CellRole.PRIMARY, "262", "02", cellId = 1)))
    }
}
