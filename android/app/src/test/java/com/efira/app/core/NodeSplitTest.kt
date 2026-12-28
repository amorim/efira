package com.efira.app.core

import com.efira.app.modem.CellRole
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class NodeSplitTest {
    private val day = LocalDate.of(2026, 12, 28)

    private fun met(cell: Long, pci: Int, node: Long = 1000, rat: Rat = Rat.LTE) =
        RadioCell(rat, CellRole.PRIMARY, "001", "01", tac = 7, cellId = if (rat == Rat.NR) (node shl 12) or cell else node * 256 + cell, pci = pci, arfcn = if (rat == Rat.NR) 628_800 else 1300)

    private fun cell(cell: Long, pci: Int, node: Long = 1000, rat: Rat = Rat.LTE, lat: Double = 50.0) = CollectedCell.ofItsOwnSite(met(cell, pci, node, rat), 24, day)!!.placedAt(lat, 8.0, 0)

    private fun Collection<CollectedCell>.byKey() = associateBy { it.key }
    private fun Map<CellKey, CollectedCell>.told() = values.map { "${it.site}/${it.cell} ${if (it.placed) "%.2f".format(java.util.Locale.ROOT, it.lat) else "-"}" }
    private fun Map<CellKey, CollectedCell>.of(number: Long) = values.first { it.cell == number }

    private val cells = listOf(cell(1, 11), cell(2, 12), cell(3, 13)).byKey()
    private val split = NodeSplit.split(cells, setOf(cells.of(3).key), 50.04, 8.0)

    @Test
    fun someCellsStandElsewhere() {
        assertEquals("eNB 1000 #2", NodeSplit.nameOf(cells, setOf(cells.of(3).key)))
        assertEquals(listOf("eNB 1000/1 50.00", "eNB 1000/2 50.00", "eNB 1000 #2/3 50.04"), split.told())
        assertNotEquals(split.of(1).nodeKey, split.of(3).nodeKey)
        assertEquals(split.of(1).nodeKey, split.of(3).homeKey)
        val index = FileCellIndex.build(emptyList(), split.values)
        assertEquals(listOf("eNB 1000", "eNB 1000 #2"), index.own!!.data!!.sites.map { it.name })
        assertEquals("the modem's cell is on its own mast", 50.04, index.resolve(met(3, 13), null, null)!!.site.lat, 1e-6)
        val third = NodeSplit.split(split, setOf(split.of(2).key), 50.08, 8.0)
        assertEquals(listOf("eNB 1000/1 50.00", "eNB 1000 #3/2 50.08", "eNB 1000 #2/3 50.04"), third.told())
        assertEquals(cells.told(), NodeSplit.whole(split, setOf(split.of(3).nodeKey)).told())
        assertTrue(NodeSplit.whole(split, setOf(split.of(3).nodeKey)).of(3).saysAs(cells.of(3)))
    }

    @Test
    fun theNameStaysWithTheRest() {
        val named = MastJoin.named(cells, setOf(cells.of(1).nodeKey), "Old Mill")
        val after = NodeSplit.split(named, setOf(named.of(3).key), 50.04, 8.0)
        assertEquals(listOf("Old Mill/1 50.00", "Old Mill/2 50.00", "eNB 1000 #2/3 50.04"), after.told())
        val both = MastJoin.named(after, setOf(after.of(3).nodeKey), "Arena")
        assertEquals(listOf("Old Mill", "Old Mill", "Arena"), both.values.map { it.site })
        assertEquals("taken back, it is the mast's again", listOf("Old Mill", "Old Mill", "Old Mill"), NodeSplit.whole(both, setOf(both.of(3).nodeKey)).values.map { it.site })
    }

    @Test
    fun nobodyKnowsWhereANewCellOfASplitNodeStands() {
        fun after(cells: Map<CellKey, CollectedCell>, met: RadioCell) = CollectedCells.after(cells, met, day, FileCellIndex.Lacking.Site, 24)
        assertEquals("a whole one takes any", "eNB 1000/21 50.00", after(cells, met(21, 77)).told().last())
        val unknown = after(split, met(29, 99))
        assertEquals("eNB 1000 #3/29 -", unknown.told().last())
        assertEquals("nor does its PCI tell", "eNB 1000 #4/23 -", after(unknown, met(23, 13)).told().last())
        assertEquals("met again it stays", unknown.told(), after(unknown, met(29, 99)).told())
        assertEquals("with another PCI too", "eNB 1000 #2/3 50.04", after(split, met(3, 14)).told()[2])
        assertEquals(14, after(split, met(3, 14)).of(3).code)
        assertEquals("another node is whole", "eNB 2000/29 -", after(split, met(29, 99, node = 2000)).told().last())
    }

    /** A file that has the node by now takes the cells that stand there, not those split off. */
    @Test
    fun aFilesSiteLeavesThePartAlone() {
        val file = CellFiles.Entry("p", "plan.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse("tech;mcc;mnc;site;lat;lon;node;cell;code;channel;tac\nLTE;001;01;Mill;50.0;8.0;1000;1;11;1300;7"))
        val index = FileCellIndex.build(listOf(file), split.values)
        assertEquals(mapOf(2L to "Mill", 3L to "eNB 1000 #2"), index.collected.associate { it.cell.cell to it.site.name })
        val lacks = index.lacking(met(3, 14), day)
        assertFalse((lacks as FileCellIndex.Lacking.Cell).known)
        assertEquals("eNB 1000 #2/3 50.04", CollectedCells.after(split, met(3, 14), day, lacks, 24).told()[2])
        assertEquals("eNB 1000 #3/29 -", CollectedCells.after(split, met(29, 99), day, index.lacking(met(29, 99), day), 24).told().last())
        assertEquals("a whole node's goes to the file's site", "Mill/29 50.00", CollectedCells.after(cells, met(29, 99), day, index.lacking(met(29, 99), day), 24).told().last())
    }

    @Test
    fun ofAMastOfSeveralNodes() {
        val nr = cell(1, 11, node = 3000, rat = Rat.NR)
        val all = MastJoin.join((cells.values + nr).toList().byKey(), setOf(nr.nodeKey), setOf(cells.of(2).nodeKey), null)
        assertEquals(1, all.values.map { it.joined }.distinct().size)
        // An LTE cell and all of the gNB: the gNB goes as it is.
        val gone = NodeSplit.split(all, setOf(all.of(3).key, nr.key), 50.04, 8.0)
        assertEquals(listOf("eNB 1000/1 50.00", "eNB 1000/2 50.00", "eNB 1000 #2/3 50.04", "gNB 3000/1 50.04"), gone.told())
        assertEquals(setOf(gone.of(3).nodeKey, nr.nodeKey), MastJoin.with(gone.values, nr.nodeKey))
        assertEquals("the eNB is not on their mast", setOf(cells.of(2).nodeKey), MastJoin.with(gone.values, cells.of(2).nodeKey))
        // The node the mast was called by leaves it.
        val left = NodeSplit.split(all, all.values.filter { it.tech == CellTech.LTE }.map { it.key }.toSet(), 50.04, 8.0)
        assertEquals(setOf(nr.nodeKey), MastJoin.with(left.values, nr.nodeKey))
        assertEquals(setOf(cells.of(2).nodeKey), MastJoin.with(left.values, cells.of(2).nodeKey))
    }

    @Test
    fun partsThatMeetOnAMastAreOneAgain() {
        val part = split.of(3).nodeKey
        val home = split.of(1).nodeKey
        val back = MastJoin.join(split, setOf(part), setOf(home), null)
        assertEquals(cells.told(), back.told())
        assertTrue(back.values.all { it.joined == null && it.split == 0 })
        val there = MastJoin.join(split, setOf(home), setOf(part), null)
        assertEquals("the node itself at the part's place", listOf("eNB 1000/1 50.04", "eNB 1000/2 50.04", "eNB 1000/3 50.04"), there.told())
        assertTrue(there.values.all { it.split == 0 })
        val three = NodeSplit.split(split, setOf(split.of(2).key), 50.08, 8.0)
        val two = MastJoin.join(three, setOf(three.of(2).nodeKey), setOf(three.of(3).nodeKey), null)
        assertEquals(listOf("eNB 1000/1 50.00", "eNB 1000 #2/2 50.04", "eNB 1000 #2/3 50.04"), two.told())
    }

    @Test
    fun onlyTheAppsOwnCopySaysIt() {
        val kept = StringBuilder().also { out -> CollectedCells.write(out, split.values, joins = true) { "new" } }.toString()
        assertTrue(CollectedCells.read(kept.lineSequence()).zip(split.values).all { (read, written) -> read.saysAs(written) && read.nodeKey == written.nodeKey })
        val shared = StringBuilder().also { out -> CollectedCells.write(out, split.values) { "new" } }.toString()
        assertFalse("split" in shared.lines()[0])
        assertEquals("as a file they are two sites", listOf("eNB 1000" to 2, "eNB 1000 #2" to 1), CellFileParser.parse(shared).sites.map { it.name to it.cells.size })
    }
}
