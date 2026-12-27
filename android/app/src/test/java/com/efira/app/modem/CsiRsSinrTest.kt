package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.toJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Whose a CSI-RS SINR is with several NR cells: the one RRC tells, or nobody's. */
class CsiRsSinrTest {
    private fun node(name: String, value: String? = null, vararg children: AsnNode) = AsnNode(name, value, children.toList())
    private fun list(name: String, items: List<AsnNode>) = node(name, null, *items.mapIndexed { at, it -> node("[$at]", it.value, *it.children.toTypedArray()) }.toTypedArray())
    private fun ids(name: String, values: List<Int>) = list(name, values.map { node("", "$it") })

    /** A CSI-RS resource: id, period and offset in slots; aperiodic without a period. */
    private class Rs(val id: Int, val period: Int? = null, val offset: Int = 0)

    /** csi-MeasConfig with [sets] of resources. */
    private fun csi(vararg sets: List<Rs>) = node("csi-MeasConfig", null, node(
        "setup", null,
        list("nzp-CSI-RS-ResourceToAddModList", sets.flatMap { it }.distinctBy { it.id }.map {
            node("", null, *listOfNotNull(
                node("nzp-CSI-RS-ResourceId", "${it.id}"), node("resourceMapping", null, node("nrofPorts", "p4")),
                it.period?.let { period -> node("periodicityAndOffset", null, node("slots$period", "${it.offset}")) },
            ).toTypedArray())
        }),
        list("nzp-CSI-RS-ResourceSetToAddModList", sets.mapIndexed { at, set -> node("", null, node("nzp-CSI-ResourceSetId", "$at"), ids("nzp-CSI-RS-Resources", set.map { it.id })) }),
    ))

    private class CellOf(val pci: Int, val ssb: Long, val scs: Int, val csi: AsnNode?)

    private fun common(c: CellOf) = arrayOf(
        node("physCellId", "${c.pci}"),
        node("downlinkConfigCommon", null, node("frequencyInfoDL", null, node("absoluteFrequencySSB", "${c.ssb}"), list("scs-SpecificCarrierList", listOf(node("", null, node("subcarrierSpacing", "kHz${c.scs}")))))),
    )

    private fun group(name: String, id: Int, spcell: CellOf?, scells: Map<Int, CellOf> = emptyMap(), sync: Boolean = false) = node(name, null, *listOfNotNull(
        node("cellGroupId", "$id"),
        spcell?.let { c ->
            node("spCellConfig", null, *listOfNotNull(
                node("servCellIndex", if (id == 0) "0" else "16"),
                if (sync) node("reconfigurationWithSync", null, node("spCellConfigCommon", null, *common(c))) else null,
                node("spCellConfigDedicated", null, *listOfNotNull(c.csi).toTypedArray()),
            ).toTypedArray())
        },
        if (scells.isEmpty()) null else list("sCellToAddModList", scells.map { (index, c) ->
            node("", null, node("sCellIndex", "$index"), node("sCellConfigCommon", null, *common(c)), node("sCellConfigDedicated", null, *listOfNotNull(c.csi).toTypedArray()))
        }),
    ).toTypedArray())

    private var number = 0L
    private var clock = 0L
    private var tree: AsnNode = node("")
    private val tracker = CsiPortsTracker { tree }

    private fun on(name: String, content: AsnNode) {
        tree = content
        tracker.on(L3Message(++number, clock, 1, L3Layer.NR_RRC, false, "DL-DCCH", name, null, null, null, ByteArray(0)))
    }

    private fun setup() = on("RRC Setup", node("rrcSetup", null, node("masterCellGroup")))
    private fun master(group: AsnNode) = on("RRC Reconfiguration", node("rrcReconfiguration", null, node("nonCriticalExtension", null, group)))
    private fun reconfigure(spcell: CellOf?, scells: Map<Int, CellOf> = emptyMap(), sync: Boolean = false) = master(group("masterCellGroup", 0, spcell, scells, sync))

    private fun carrier(cell: CellOf, primary: Boolean): DiagNrCarrier = DiagStats.parse(
        JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":$primary,"pci":${cell.pci},"arfcn":${cell.ssb},"scs":${cell.scs}}]}"""),
    ).nr.single()

    private fun sinrs(measured: List<CsiRsSinr>, vararg cells: CellOf, readAt: Long? = null): List<Double?> =
        tracker.snapshot().sinrs(0, measured, cells.mapIndexed { at, cell -> carrier(cell, at == 0) }, readAt).map { it?.sinr }

    private fun measured(resource: Int, atMs: Double?, sinr: Int, index: Int = 0) = CsiRsSinr(resource, index, atMs, 10, 10 * sinr, List(4) { 10 }, List(4) { 10 * sinr })

    // vodafone.de on an Exynos 2200: resource 5 on n3 (6 ms into 20) and on n78 (1 ms into 20). A record comes 2.65 ms after the
    // slot at 15 kHz, 1.55 ms after it at 30 kHz.
    private val n3 = CellOf(342, 372750, 15, csi(listOf(Rs(5, 20, 6))))
    private val n78 = CellOf(83, 628800, 30, csi(listOf(Rs(5, 40, 2))))

    @Test
    fun oneNumberOnTwoCarriersGoesByItsSlot() {
        setup()
        reconfigure(n3, mapOf(1 to n78))
        val both = listOf(measured(5, 8.7, 7), measured(5, 28.6, 7), measured(5, 2.5, 5), measured(5, 22.6, 5))
        assertEquals(listOf(7.0, 5.0), sinrs(both, n3, n78))
        // The SCell not measured this second: none for it, the primary cell keeps its own.
        assertEquals(listOf(7.0, null), sinrs(both.take(2), n3, n78))
        // A time that fits neither, or none at all.
        assertEquals(listOf(null, null), sinrs(listOf(measured(5, 13.0, 9)), n3, n78))
        assertEquals(listOf(null, null), sinrs(listOf(measured(5, null, 9)), n3, n78))
        // A resource neither has.
        assertEquals(listOf(null, null), sinrs(listOf(measured(6, 8.7, 9)), n3, n78))
    }

    @Test
    fun theSameNumberInTheSameSlotIsNobodys() {
        // vodafone.de SA, n28 with n3: resource 28 at slot 1 of 40 on both.
        val n28 = CellOf(424, 156510, 15, csi(listOf(Rs(28, 40, 1))))
        val other = CellOf(586, 372750, 15, csi(listOf(Rs(28, 40, 1))))
        setup()
        reconfigure(n28, mapOf(1 to other))
        assertEquals(listOf(null, null), sinrs(listOf(measured(28, 3.6, 9), measured(28, 3.7, -2)), n28, other))
        // The SCell released, the primary cell is alone.
        master(node("masterCellGroup", null, node("cellGroupId", "0"), ids("sCellToReleaseList", listOf(1))))
        assertEquals(listOf(9.0), sinrs(listOf(measured(28, 3.6, 9)), n28))
    }

    @Test
    fun theBestBeamOfTheCarrier() {
        // An n78 carrier with four beams 5 ms apart, beside n28's resource 28.
        val beams = CellOf(386, 631968, 30, csi(listOf(Rs(44, 80, 10), Rs(45, 80, 0), Rs(46, 80, 20), Rs(47, 80, 30))))
        val n28 = CellOf(424, 156510, 15, csi(listOf(Rs(28, 40, 1))))
        setup()
        reconfigure(beams, mapOf(17 to n28))
        val second = listOf(measured(45, 1.5, -4, 1), measured(44, 6.5, 9, 0), measured(46, 11.5, -1, 2), measured(47, 16.5, -5, 3), measured(28, 3.6, -3))
        assertEquals(listOf(9.0, -3.0), sinrs(second, beams, n28))
        // At another place in the set than RRC gave it, it is not that resource.
        assertEquals(listOf(null, -3.0), sinrs(listOf(measured(45, 1.5, 9, 0), measured(28, 3.6, -3)), beams, n28))
    }

    @Test
    fun anAperiodicResourceGoesByItsNumber() {
        // Two n78 beside LTE: resource 32 in one slot on both, 33 without a period on the first alone. It comes with place 1.
        val first = CellOf(436, 635232, 30, csi(listOf(Rs(32, 20, 2)), listOf(Rs(33))))
        val second = CellOf(440, 628608, 30, csi(listOf(Rs(32, 20, 2))))
        setup()
        reconfigure(first, mapOf(17 to second))
        val shared = listOf(measured(32, 2.55, 29), measured(32, 12.55, 31))
        assertEquals(listOf(33.0, null), sinrs(shared + measured(33, 5.0, 33, 1) + measured(33, 20.0, 33, 1), first, second))
        assertEquals(listOf(33.0, null), sinrs(shared + measured(33, null, 33, 1), first, second))
        // On both cells it is nobody's.
        val alike = CellOf(440, 628608, 30, csi(listOf(Rs(32, 20, 2)), listOf(Rs(33))))
        reconfigure(null, mapOf(17 to alike))
        assertEquals(listOf(null, null), sinrs(listOf(measured(33, 5.0, 33, 1)), first, alike))
    }

    @Test
    fun aPeriodicResourceInItsSlotIsNotAnothersAperiodicOne() {
        val first = CellOf(436, 635232, 30, csi(listOf(Rs(32, 40, 0), Rs(33, 40, 10), Rs(34, 40, 20)), listOf(Rs(35))))
        val second = CellOf(440, 628608, 30, csi(listOf(Rs(32, 40, 20), Rs(33, 40, 30), Rs(34, 40, 0), Rs(35, 40, 30))))
        setup()
        reconfigure(first, mapOf(17 to second))
        // 15 ms into 20, 1.55 ms before the record: the SCell's. At any other time only the primary cell can have sent it.
        assertEquals(listOf(null, 9.0), sinrs(listOf(measured(35, 16.53, 9, 3)), first, second))
        assertEquals(listOf(4.0, null), sinrs(listOf(measured(35, 5.0, 4, 3)), first, second))
        assertEquals(listOf(4.0, 9.0), sinrs(listOf(measured(35, 16.53, 9, 3), measured(35, 5.0, 4, 3)), first, second))
        // Without its time it can be either's.
        assertEquals(listOf(null, null), sinrs(listOf(measured(35, null, 9, 3)), first, second))
    }

    @Test
    fun nobodysWhileACellsConfigurationIsUnknown() {
        // Listening began mid-connection: the primary cell may have any resource, the SCell's number too.
        reconfigure(CellOf(0, 0, 15, null), mapOf(1 to n78))
        assertEquals(listOf(null, null), sinrs(listOf(measured(5, 2.5, 5)), n3, n78))
        // One of its resources known since, and the SCell known whole: the primary cell's can be told, the SCell's cannot.
        reconfigure(CellOf(0, 0, 15, n3.csi))
        assertEquals(listOf(7.0, null), sinrs(listOf(measured(5, 8.7, 7), measured(5, 2.5, 5)), n3, n78))
        // The next connection is heard from its start.
        setup()
        reconfigure(n3, mapOf(1 to n78))
        assertEquals(listOf(7.0, 5.0), sinrs(listOf(measured(5, 8.7, 7), measured(5, 2.5, 5)), n3, n78))
        // A carrier of the reading that RRC did not name.
        assertEquals(listOf(null, null, null), sinrs(listOf(measured(5, 8.7, 7)), n3, n78, CellOf(1, 1, 15, null)))
    }

    @Test
    fun aResumedConnectionIsNotKnownWhole() {
        // The primary cell's stored configuration, not said again, may hold the SCell's number in its slot.
        setup()
        on("RRC Release", node("rrcRelease"))
        on("RRC Resume", node("rrcResume"))
        reconfigure(CellOf(0, 0, 15, csi(listOf(Rs(7, 20, 6)))), mapOf(1 to n78))
        assertEquals(listOf(4.0, null), sinrs(listOf(measured(7, 8.7, 4), measured(5, 2.5, 5)), n3, n78))
    }

    @Test
    fun aHandoverKeepsTheResources() {
        setup()
        reconfigure(n3, mapOf(1 to n78))
        // A delta: the new cell's CSI-RS is not said again.
        val next = CellOf(257, 372750, 15, null)
        reconfigure(next, sync = true)
        assertEquals(listOf(7.0, 5.0), sinrs(listOf(measured(5, 8.7, 7), measured(5, 2.5, 5)), next, n78))
    }

    @Test
    fun theSecondaryGroupOfNrDcHasFramesOfItsOwn() {
        setup()
        reconfigure(n3)
        on("RRC Reconfiguration", node("rrcReconfiguration", null, group("secondaryCellGroup", 1, n78, sync = true)))
        // Its resource 5 can come at the primary cell's time.
        assertEquals(listOf(null, null), sinrs(listOf(measured(5, 8.7, 7)), n3, n78))
    }

    @Test
    fun aBeamsNewSlotsAndTheOnesBefore() {
        // telekom.de SA: n78 beside n1 moves its three CSI-RS to other slots every few seconds.
        fun beams(vararg offsets: Int) = CellOf(748, 636768, 30, csi(offsets.mapIndexed { at, offset -> Rs(32 + at, 40, offset) }))
        val n1 = CellOf(85, 431070, 15, csi(listOf(Rs(28, 40, 1))))
        val first = beams(0, 10, 20)
        val own = measured(28, 3.8, 14)
        val old = listOf(measured(32, 1.8, -7, 0), measured(33, 6.8, -9, 1), measured(34, 11.8, -1, 2))
        val new = listOf(measured(32, 16.8, 3, 0), measured(33, 11.7, -1, 1), measured(34, 6.7, -10, 2))
        setup()
        reconfigure(n1, mapOf(1 to first))
        assertEquals(listOf(14.0, -1.0), sinrs(old + own, n1, first, readAt = 5_000))
        clock = 5_500
        reconfigure(null, mapOf(1 to beams(30, 20, 10)))
        // The reading of that second still has the old slots' measurements alone, then some of the new ones', which count.
        assertEquals(listOf(14.0, -1.0), sinrs(old + own, n1, first, readAt = 6_000))
        assertEquals(listOf(14.0, 3.0), sinrs(old + new + own, n1, first, readAt = 6_000))
        // Later nothing can come in the old slots.
        assertEquals(listOf(14.0, null), sinrs(old + own, n1, first, readAt = 8_000))
        assertEquals(listOf(14.0, null), sinrs(old + own, n1, first))
    }

    @Test
    fun aReleasedCellsLastSecondIsNotThePrimaryCells() {
        // vodafone.de SA: n28 and n3 alike; n3 is released, and the second's sum still has it.
        val n28 = CellOf(424, 156510, 15, csi(listOf(Rs(28, 40, 1))))
        val other = CellOf(586, 372750, 15, csi(listOf(Rs(28, 40, 1))))
        setup()
        reconfigure(n28, mapOf(1 to other))
        clock = 5_500
        master(node("masterCellGroup", null, node("cellGroupId", "0"), ids("sCellToReleaseList", listOf(1))))
        assertEquals(listOf(null), sinrs(listOf(measured(28, 3.6, 9)), n28, readAt = 6_000))
        assertEquals(listOf(9.0), sinrs(listOf(measured(28, 3.6, 9)), n28, readAt = 8_000))
    }

    @Test
    fun onThePage() {
        setup()
        reconfigure(n3, mapOf(1 to n78))
        fun page(ports: CsiPorts?, measured: List<CsiRsSinr>): List<DiagNrCarrier> {
            val diag = DiagStats(1_000, emptyList(), nr = listOf(carrier(n3, true), carrier(n78, false)), nrCsiSinr = measured)
            // As an anonymous copy keeps it.
            val copied = DiagStats.parse(diag.toJson())
            assertEquals(measured, copied.nrCsiSinr)
            val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = n3.pci, arfcn = n3.ssb.toInt(), band = 3)
            val sim = SimRadio(1, 0, "vodafone.de", NetworkMode.NR_SA, listOf(cell), diag = copied)
            return ResolvedSim(sim, null, ResolvedCell(cell, null), emptyList(), emptyList()).withPorts(ports).sim.diag!!.nr
        }
        val second = listOf(measured(5, 8.75, 7), measured(5, 2.5, 5))
        val shown = page(tracker.snapshot(), second)
        assertEquals(listOf(7.0, 5.0), shown.map { it.csiSinr })
        assertEquals(listOf(7.0, 7.0, 7.0, 7.0), shown[0].csiSinrRx)
        // No RRC in the log, or none measured.
        assertEquals(listOf(null, null), page(CsiPorts.NONE, second).map { it.csiSinr })
        assertEquals(listOf(null, null), page(null, second).map { it.csiSinr })
        assertNull(page(tracker.snapshot(), emptyList())[0].csiSinr)
    }
}
