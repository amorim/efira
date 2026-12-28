package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.toJson
import com.efira.app.ui.modem.beamsOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** An NR carrier's beams: the SSB bitmaps, the precoder on the panel's grid, and what RRC says of both. */
class NrBeamsTest {
    private fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())

    private fun packed(rank: Int, x1: Int, report: Int? = 0) = NrPmi(rank, 0, report, 0, listOf(x1))

    @Test
    fun ssbPositions() {
        fun of(tdd: Boolean, vararg fields: AsnNode) = SsbBeams.of(node("ssb-PositionsInBurst", *fields), tdd)
        // n78 with seven beams, n1 with one in the third place.
        val seven = of(true, leaf("mediumBitmap", "'11111110'B"))!!
        assertEquals(7 to 8, seven.count to seven.slots)
        assertTrue(0 in seven && 6 in seven && 7 !in seven)
        val one = of(false, leaf("shortBitmap", "'0010'B"))!!
        assertEquals(listOf(2), (0 until one.slots).filter { it in one })
        // FR2's 64 places are written in hex.
        val many = of(true, leaf("longBitmap", "ffff0fffffff0800 (64 bits)"))!!
        assertEquals(64, many.slots)
        assertEquals(45, many.count)
        assertTrue(15 in many && 16 !in many && 20 in many && 52 in many && 53 !in many)
        // SIB1 has eight bits for any frequency, and the groups in FR2.
        assertEquals(SsbBeams(1L shl 3, 4), of(false, leaf("inOneGroup", "'00010000'B")))
        assertEquals(SsbBeams(1L, 8), of(true, leaf("inOneGroup", "'10000000'B")))
        assertEquals(SsbBeams(0b11L or (0b11L shl 16), 64), of(true, leaf("inOneGroup", "'11000000'B"), leaf("groupPresence", "'10100000'B")))
        assertNull(of(true))
        assertNull(SsbBeams.of(null, true))
    }

    @Test
    fun packedPrecoderByPanelAndRank() {
        // Numbers of real B8A7 records: 8 × 2 (32 ports) and 2 × 1 of an SA cell, 2 × 2 of another.
        val large = NrPanel(8, 2)
        assertEquals(listOf(27, 1, 0), packed(2, 868).on(large)!!.let { listOf(it.i11, it.i12, it.i13) })
        assertEquals(listOf(27, 1), packed(1, 217).on(large)!!.let { listOf(it.column, it.row) })
        // Ranks 3 and 4 of a large panel: half the columns, two wide.
        val half = packed(3, 367).on(large)!!
        assertEquals(listOf(11, 3, 3), listOf(half.i11, half.i12, half.i13))
        assertEquals(22 to 2, half.column to half.width)
        assertNull(half.second)
        assertEquals(listOf(7, 0, 1), packed(2, 15).on(NrPanel(2, 1))!!.let { listOf(it.i11, it.i12, it.i13) })
        assertEquals(listOf(7, 0, 0), packed(4, 7).on(NrPanel(2, 1))!!.let { listOf(it.i11, it.i12, it.i13) })
        val square = packed(4, 189).on(NrPanel(2, 2))!!
        assertEquals(listOf(5, 7, 1), listOf(square.i11, square.i12, square.i13))
        // Another panel's number is too long for this one.
        assertNull(packed(2, 868).on(NrPanel(2, 2)))
        assertNull(packed(1, 8).on(NrPanel(2, 1)))
    }

    @Test
    fun secondBeam() {
        fun second(panel: NrPanel, rank: Int, i13: Int) = NrPmi(rank, null, null, 0, listOf(6, 0, i13)).on(panel)?.second
        // Rank 2 with i1,3 = 0: both layers on one beam. Otherwise four beams further, over the edge from the start again.
        assertNull(second(NrPanel(2, 2), 2, 0))
        assertEquals(2 to 0, second(NrPanel(2, 2), 2, 1))
        assertEquals(6 to 4, second(NrPanel(2, 2), 2, 2))
        assertEquals(2 to 4, second(NrPanel(2, 2), 2, 3))
        assertEquals(14 to 0, second(NrPanel(8, 2), 2, 3))
        assertEquals(2 to 0, second(NrPanel(4, 1), 2, 3))
        assertEquals(2 to 0, second(NrPanel(2, 1), 2, 1))
        // Ranks 3 and 4 always use two.
        assertEquals(2 to 0, second(NrPanel(2, 1), 3, 0))
        assertEquals(10 to 0, second(NrPanel(4, 1), 4, 0))
        assertEquals(2 to 4, second(NrPanel(2, 2), 4, 2))
        assertNull(second(NrPanel(2, 2), 4, 3))
        assertNull(second(NrPanel(2, 2), 1, 0))
        // A source with four bits for i1,1 cannot name a beam of 32.
        assertNull(NrPmi(1, null, null, 0, listOf(6, 0, 0), i11Bits = 4).on(NrPanel(8, 2)))
        assertEquals(6, NrPmi(1, null, null, 0, listOf(6, 0, 0), i11Bits = 4).on(NrPanel(4, 1))!!.column)
    }

    @Test
    fun theReportAPrecoderBelongsTo() {
        val eight = NrCsiReport(0, 8, NrPanel(2, 2), 4)
        val wide = NrCsiReport(1, 8, NrPanel(4, 1), 1)
        val both = NrBeamSetup(listOf(eight, wide), null)
        assertEquals(wide, both.reportOf(packed(1, 0, report = 1)))
        // Unnamed, two panels leave it open; one panel with other CSI-RS beams leaves only those open.
        assertNull(both.reportOf(packed(1, 0, report = null)))
        assertEquals(eight.copy(beams = null), NrBeamSetup(listOf(eight, eight.copy(id = 3, beams = 1)), null).reportOf(null))
        assertNull(NrBeamSetup(emptyList(), "1T4R").reportOf(null))
    }

    private fun items(name: String, vararg items: AsnNode) = node(name, *items.mapIndexed { at, it -> node("[$at]", *it.children.toTypedArray()) }.toTypedArray())
    private fun ids(name: String, vararg values: Int) = node(name, *values.mapIndexed { at, v -> leaf("[$at]", "$v") }.toTypedArray())

    private fun report(id: Int, resources: Int, layout: String, mode: String = "1", quantity: String = "cri-RI-PMI-CQI") = node(
        "r", leaf("reportConfigId", "$id"), leaf("resourcesForChannelMeasurement", "$resources"), node("reportQuantity", leaf(quantity, "")),
        node("codebookConfig", node("codebookType", node(
            "type1", node("subType", node("typeI-SinglePanel", node("nrOfAntennaPorts", if (layout == "two") node("two") else node("moreThanTwo", node("n1-n2", leaf("$layout-TypeI-SinglePanel-Restriction", "")))))),
            leaf("codebookMode", mode),
        ))),
    )

    /** An SA PCell with four CSI-RS beams of eight ports, a tracking signal, sounding from four antennas in turn. */
    private fun reconfiguration(vararg reports: AsnNode, sets: Array<AsnNode> = arrayOf(sounding(0, "codebook", 0), sounding(1, "antennaSwitching", 1, 2, 3, 4))) = node(
        "rrcReconfiguration", node("nonCriticalExtension", node("masterCellGroup", leaf("cellGroupId", "0"), node(
            "spCellConfig",
            node("reconfigurationWithSync", node("spCellConfigCommon", leaf("physCellId", "805"))),
            node(
                "spCellConfigDedicated",
                node("uplinkConfig", items("uplinkBWP-ToAddModList", node("p", leaf("bwp-Id", "1"), node("bwp-Dedicated", node("srs-Config", node(
                    "setup", items("srs-ResourceSetToAddModList", *sets),
                    items("srs-ResourceToAddModList", *(0..4).map { node("s", leaf("srs-ResourceId", "$it"), leaf("nrofSRS-Ports", "port1")) }.toTypedArray()),
                )))))),
                node("csi-MeasConfig", node(
                    "setup",
                    items("nzp-CSI-RS-ResourceToAddModList", *(0..5).map { node("n", leaf("nzp-CSI-RS-ResourceId", "$it"), node("resourceMapping", leaf("nrofPorts", if (it < 4) "p8" else "p1"))) }.toTypedArray()),
                    items(
                        "nzp-CSI-RS-ResourceSetToAddModList",
                        node("s", leaf("nzp-CSI-ResourceSetId", "0"), ids("nzp-CSI-RS-Resources", 0, 1, 2, 3)),
                        node("s", leaf("nzp-CSI-ResourceSetId", "1"), ids("nzp-CSI-RS-Resources", 4, 5), leaf("trs-Info", "true")),
                    ),
                    items(
                        "csi-ResourceConfigToAddModList",
                        node("c", leaf("csi-ResourceConfigId", "0"), node("csi-RS-ResourceSetList", node("nzp-CSI-RS-SSB", ids("nzp-CSI-RS-ResourceSetList", 0, 1)))),
                    ),
                    items("csi-ReportConfigToAddModList", *reports),
                )),
            ),
        ))),
    )

    private fun sounding(id: Int, usage: String, vararg resources: Int) =
        node("s", leaf("srs-ResourceSetId", "$id"), ids("srs-ResourceIdList", *resources), node("resourceType", node("periodic")), leaf("usage", usage))

    private fun setup(vararg trees: AsnNode): NrBeamSetup? {
        var tree = trees[0]
        val tracker = CsiPortsTracker { tree }
        trees.forEachIndexed { at, one ->
            tree = one
            tracker.on(L3Message(at + 1L, at + 1L, 1, L3Layer.NR_RRC, false, "DL-DCCH", if (one.name == "rrcSetup") "RRC Setup" else "RRC Reconfiguration", null, null, null, ByteArray(0)))
        }
        return tracker.snapshot().beams(0, 805, 641760, primary = true)
    }

    @Test
    fun panelAndResourcesFromRrc() {
        val told = setup(reconfiguration(report(0, 0, "two-two"), report(1, 0, "two-two", quantity = "cri-RSRP")))!!
        // The tracking signal's resources are no beams to choose from, and a beam level report has no precoder.
        assertEquals(listOf(NrCsiReport(0, 8, NrPanel(2, 2), 4)), told.reports)
        assertEquals("1T4R", told.srs)
        // codebookMode 2 lays the PMI out otherwise: the ports are known, the panel's grid is not read.
        assertEquals(NrCsiReport(0, 8, null, 4), setup(reconfiguration(report(0, 0, "two-two", mode = "2")))!!.reports.single())
    }

    @Test
    fun aHandoverKeepsTheResources() {
        // It sends the report anew and leaves out the resources, which stay as they were.
        val handover = node("rrcReconfiguration", node("nonCriticalExtension", node("masterCellGroup", leaf("cellGroupId", "0"), node(
            "spCellConfig", node("reconfigurationWithSync", node("spCellConfigCommon", leaf("physCellId", "805"))),
            node("spCellConfigDedicated", node("csi-MeasConfig", node("setup", items("csi-ReportConfigToAddModList", report(0, 0, "four-one"))))),
        ))))
        assertEquals(listOf(NrCsiReport(0, 8, NrPanel(4, 1), 4)), setup(reconfiguration(report(0, 0, "two-two")), handover)!!.reports)
    }

    @Test
    fun soundingWithoutSwitching() {
        val only = arrayOf(sounding(0, "codebook", 0))
        // Heard from the connection's start there is none; joined later, the set may have been there before.
        assertEquals("Off", setup(node("rrcSetup", node("masterCellGroup", node("spCellConfig"))), reconfiguration(report(0, 0, "two-two"), sets = only))!!.srs)
        assertNull(setup(reconfiguration(report(0, 0, "two-two"), sets = only))!!.srs)
    }

    private fun carrier(pmi: String) =
        DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":805,"arfcn":641760,"band":78,"ssb":1,"rsrp":-73.9$pmi}]}"""))

    @Test
    fun precoderInTheReadingsJson() {
        fun read(pmi: String) = carrier(""","pmi":$pmi""")
        assertEquals(NrPmi(2, 3, 0, 1, listOf(56)), read("[2,3,0,1,56]").nr[0].pmi)
        val told = NrPmi(4, null, null, 0, listOf(5, 5, 1), i11Bits = 4)
        assertEquals(told, read("[4,-1,-1,0,5,5,1,4]").nr[0].pmi)
        // A log's own readings read back the same.
        assertEquals(told, DiagStats.parse(JSONObject(read("[4,-1,-1,0,5,5,1,4]").toJson().toString())).nr[0].pmi)
        assertNull(read("[1,2]").nr[0].pmi)
        assertNull(carrier("").nr[0].pmi)
    }

    private fun resolved(pmi: String): ResolvedSim {
        val diag = carrier(pmi).let { d -> d.copy(nr = d.nr.map { it.copy(beamSetup = NrBeamSetup(listOf(NrCsiReport(0, 8, NrPanel(2, 2), 4)), "1T4R"), ssbBeams = SsbBeams(0x7F, 8)) }) }
        fun cell(role: CellRole, pci: Int, beam: Int, rsrp: Double) = RadioCell(rat = Rat.NR, role = role, pci = pci, arfcn = 641760, band = 78, beam = beam, rsrp = rsrp)
        val serving = cell(CellRole.PRIMARY, 805, 1, -73.9)
        val sim = SimRadio(1, 0, "x", NetworkMode.NR_SA, listOf(serving, cell(CellRole.NEIGHBOUR, 805, 0, -76.8), cell(CellRole.NEIGHBOUR, 804, 2, -80.0)), diag = diag)
        return ResolvedSim(sim, null, ResolvedCell(serving, null), emptyList(), emptyList())
    }

    private fun sample(at: Long, pmi: NrPmi?) = Sample(
        at = at, cellId = null, rsrp = null, rsrq = null, sinr = null, rssi = null, s1Rsrp = null, s1Sinr = null, s1Rssi = null, pusch = null, down = null, up = null,
        rbs = null, mods = null, ulMods = null, ranks = null, pmis = pmi?.let { listOf(NrPmiOf(805, 641760, it)) },
    )

    @Test
    fun whatThePageShows() {
        // Rank 1 on beam (5, 2) for two readings, then (1, 0): the trail has both, the longer stay stronger.
        val history = listOf(sample(80_000, packed(1, 9)), sample(97_000, packed(1, 42)), sample(98_000, packed(1, 42)), sample(99_000, packed(1, 8)), sample(100_000, null))
        val shown = beamsOf(resolved(""), history, leg = false).single()
        assertEquals("PCell", shown.title)
        // The same cell's other beam, not another cell's.
        assertEquals(mapOf(1 to -73.9, 0 to -76.8), shown.heard)
        // Seven of the eight places are sent.
        assertEquals((0..6).toList(), shown.beams)
        // Every report of the last ten seconds chose the first CSI-RS beam.
        assertEquals(listOf(100.0, 0.0, 0.0, 0.0), shown.resources)
        // A second without a report keeps the last one for a while.
        assertEquals(1 to 0, shown.precoder!!.let { it.column to it.row })
        assertEquals(setOf(2 * 8 + 5, 1), shown.trail.keys)
        assertEquals(1f, shown.trail.getValue(21), 1e-6f)
        assertTrue(shown.trail.getValue(1) in 0.4f..0.7f)
        assertNull(beamsOf(resolved(""), listOf(sample(90_000, packed(1, 42)), sample(100_000, null)), leg = false).single().precoder)
    }
}
