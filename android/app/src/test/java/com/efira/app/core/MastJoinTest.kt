package com.efira.app.core

import com.efira.app.modem.CellRole
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.WorkedOutPlace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class MastJoinTest {
    private val day = LocalDate.of(2026, 12, 23)

    private fun gnb(node: Long, cell: Long, lat: Double, accuracyM: Int, mnc: String = "02") = CollectedCell.ofItsOwnSite(
        RadioCell(Rat.NR, CellRole.PRIMARY, "262", mnc, tac = 46_457, cellId = (node shl 12) or cell, pci = 655, arfcn = 628_800), 24, day,
    )!!.placedAt(lat, 8.73, accuracyM)

    private fun Collection<CollectedCell>.byKey() = associateBy { it.key }
    private fun Map<CellKey, CollectedCell>.told() = values.map { "${it.site}/${it.cell} ${if (it.placed) "%.3f".format(java.util.Locale.ROOT, it.lat) else "-"} ±${it.accuracyM}" }

    private val one = gnb(2_215_319, 202, 50.177, 161)
    private val two = gnb(2_215_319, 203, 50.177, 161)
    private val other = gnb(2_215_332, 101, 50.178, 120)

    private val file = CellFiles.Entry(
        "p", "plan.csv", 0, 0, enabled = true, network = null,
        data = CellFileParser.parse(
            """
            tech;mcc;mnc;operator;site;address;lat;lon;node;cell;code;channel
            LTE;262;02;Acme;Mill;Main street 1;50.1775;8.73;700;1;11;1300
            LTE;262;01;Other;Post;;50.1775;8.73;701;1;11;1300
            LTE;262;02;Acme;Far;;50.3;8.73;702;1;11;1300
            """.trimIndent(),
        ),
    )

    private fun index(cells: Collection<CollectedCell>) = FileCellIndex.build(listOf(file), cells)
    private fun FileCellIndex.near(cell: CollectedCell) = collected.first { it.cell.key == cell.key }.let { MastJoin.near(this, it.site.mast, setOf(cell.nodeKey)) }

    @Test
    fun theMastsNearbyAreOffered() {
        val far = gnb(2_215_400, 1, 50.25, 100)
        val near = index(listOf(one, two, other, far, gnb(9, 1, 50.177, 50, mnc = "01"))).near(one)
        assertEquals("of its network alone, the nearest first", listOf("Mill", "gNB 2215332"), near.map { it.site.name })
        assertEquals(listOf(emptySet(), setOf(other.nodeKey)), near.map { it.nodes })
        assertEquals(55.6, near[0].distanceM, 1.0)
    }

    @Test
    fun twoWorkedOutPlacesBecomeOne() {
        val cells = listOf(one, two, other).byKey()
        val found = WorkedOutPlace(50.1772, 8.73, 79.5, measured = true)
        val joined = MastJoin.join(cells, setOf(one.nodeKey), setOf(other.nodeKey), found)
        assertEquals(listOf("gNB 2215319/202 50.177 ±80", "gNB 2215319/203 50.177 ±80", "gNB 2215332/101 50.177 ±80"), joined.told())
        assertEquals(setOf(one.nodeKey, other.nodeKey), MastJoin.with(joined.values, one.nodeKey))
        assertEquals("one mark on the map", 1, index(joined.values).own!!.data!!.sites.map { it.mast.index }.distinct().size)
        assertTrue(index(joined.values).near(one).none { it.nodes.isNotEmpty() })
        // Without a better place, the surer of the two.
        assertEquals(listOf(120, 120, 120), MastJoin.join(cells, setOf(one.nodeKey), setOf(other.nodeKey), null).values.map { it.accuracyM })
        // A cell met later stands with its gNB's others.
        val more = RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", tac = 46_457, cellId = (2_215_332L shl 12) or 102, pci = 7, arfcn = 628_800)
        val later = CollectedCells.after(joined, more, day, FileCellIndex.Lacking.Site, 24)
        assertEquals(joined.values.last().joined, later.values.last().joined)
        assertEquals(80, later.values.last().accuracyM)
    }

    @Test
    fun aPlaceSetByHandIsTheMasts() {
        val set = other.placedAt(50.179, 8.73, 0)
        val better = WorkedOutPlace(50.1772, 8.73, 40.0, measured = true)
        val joined = MastJoin.join(listOf(one, set).byKey(), setOf(one.nodeKey), setOf(set.nodeKey), better)
        assertEquals(listOf("gNB 2215319/202 50.179 ±0", "gNB 2215332/101 50.179 ±0"), joined.told())
        val apart = MastJoin.apart(joined, setOf(one.nodeKey, set.nodeKey)) { node -> WorkedOutPlace(50.177, 8.73, 161.0, true).takeIf { node == one.nodeKey } }
        assertEquals("it stays, the other goes back", listOf("gNB 2215319/202 50.177 ±161", "gNB 2215332/101 50.179 ±0"), apart.told())
        assertTrue(apart.values.all { it.joined == null })
        assertEquals("nothing is known of where", "gNB 2215319/202 - ±0", MastJoin.apart(joined, setOf(one.nodeKey, set.nodeKey)) { null }.told()[0])
    }

    /** Joined while the site was called by its first cell. */
    @Test
    fun onAFilesSiteWithoutANameItStaysUnderACellsName() {
        val file = CellFiles.Entry(
            "c", "cells.csv", 0, 0, enabled = true, network = null,
            data = CellFileParser.parse("tech;mcc;mnc;name;lat;lon;node;cell\nLTE;262;02;[S1] Mill;50.179;8.73;9;1\nLTE;262;02;[S2] Mill;50.179;8.73;9;2"),
        )
        val site = file.data!!.sites.single()
        assertEquals("Mill", site.name)
        for (called in listOf("Mill", "[S1] Mill")) {
            val joined = one.on(site, MastJoin.ON_FILE).under(called)
            assertEquals(called, "c", FileCellIndex.build(listOf(file), listOf(joined)).collected.single().fileId)
        }
        assertEquals(FileCellIndex.OWN, FileCellIndex.build(listOf(file), listOf(one.on(site, MastJoin.ON_FILE).under("Lane"))).collected.single().fileId)
    }

    @Test
    fun onAFilesSiteItIsOneOfItsCells() {
        val cells = listOf(one, two, other).byKey()
        val mill = index(cells.values).near(one).first().site
        val joined = MastJoin.onFile(cells, setOf(one.nodeKey), mill)
        val index = index(joined.values)
        assertEquals(listOf("Mill" to "p", "Mill" to "p", "gNB 2215332" to FileCellIndex.OWN), index.collected.map { it.site.name to it.fileId })
        assertEquals("Main street 1", joined.values.first().address)
        val met = RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", cellId = one.id, pci = 655, arfcn = 628_800)
        assertEquals("Mill", index.resolve(met, null, null)?.site?.name)
        // The file as it was without the site: it stands there all the same.
        assertEquals(FileCellIndex.OWN, FileCellIndex.build(emptyList(), joined.values).collected.first().fileId)
        val apart = MastJoin.apart(joined, setOf(one.nodeKey)) { WorkedOutPlace(50.177, 8.73, 161.0, true) }
        assertEquals(cells.told(), apart.told())
        assertNull(apart.values.first().address)
        assertTrue(apart.values.first().saysAs(one))
    }

    @Test
    fun onlyTheAppsOwnCopySaysWhoIsJoined() {
        val joined = MastJoin.join(listOf(one, other).byKey(), setOf(one.nodeKey), setOf(other.nodeKey), null).values
        val kept = StringBuilder().also { out -> CollectedCells.write(out, joined, joins = true) { "new" } }.toString()
        assertTrue(CollectedCells.read(kept.lineSequence()).zip(joined).all { (read, written) -> read.saysAs(written) && read.joined == written.joined })
        assertEquals("262002-gnb24-2215332", joined.first().joined)
        val shared = StringBuilder().also { out -> CollectedCells.write(out, joined) { "new" } }.toString()
        assertFalse("joined" in shared)
        assertFalse("2215332" in shared.lines()[1])
    }

    private fun Map<CellKey, CollectedCell>.names() = values.map { it.site }.distinct()

    @Test
    fun aMastHasOneName() {
        val cells = listOf(one, two, other).byKey()
        val named = MastJoin.named(cells, setOf(other.nodeKey), "  Mill ")
        assertEquals(listOf("gNB 2215319", "Mill"), named.names())
        val joined = MastJoin.join(named, setOf(one.nodeKey), setOf(other.nodeKey), null)
        assertEquals("the other takes its name", listOf("Mill"), joined.names())
        assertEquals("one site", listOf("Mill"), index(joined.values).own!!.data!!.sites.map { it.name })
        assertEquals("and gives it back", listOf("gNB 2215319", "Mill"), MastJoin.apart(joined, setOf(one.nodeKey, other.nodeKey)) { WorkedOutPlace(50.177, 8.73, 161.0, true) }.names())
        // Each has its own: that of the mast it is put on is taken, its own is not forgotten.
        val both = MastJoin.join(MastJoin.named(named, setOf(one.nodeKey), "Yard"), setOf(one.nodeKey), setOf(other.nodeKey), null)
        assertEquals(listOf("Mill"), both.names())
        assertEquals(listOf("Yard", "Mill"), MastJoin.apart(both, setOf(one.nodeKey, other.nodeKey)) { WorkedOutPlace(50.177, 8.73, 161.0, true) }.names())
        // Given to the whole mast it stays with one of them, or they would be one site again.
        val whole = MastJoin.named(joined, setOf(one.nodeKey, other.nodeKey), "Tower")
        assertEquals(listOf("Tower"), whole.names())
        assertEquals(listOf("gNB 2215319", "Tower"), MastJoin.apart(whole, setOf(one.nodeKey, other.nodeKey)) { WorkedOutPlace(50.177, 8.73, 161.0, true) }.names())
        assertEquals("without a name, by the numbers", listOf("gNB 2215319", "gNB 2215332"), MastJoin.named(whole, setOf(one.nodeKey, other.nodeKey), " ").names())
    }

    @Test
    fun aNameComesBackFromAFilesSite() {
        val named = MastJoin.named(listOf(one, two).byKey(), setOf(one.nodeKey), "Yard")
        val joined = MastJoin.onFile(named, setOf(one.nodeKey), index(named.values).near(one).first().site)
        assertEquals(listOf("Mill"), joined.names())
        assertEquals(listOf("Yard"), MastJoin.apart(joined, setOf(one.nodeKey)) { WorkedOutPlace(50.177, 8.73, 161.0, true) }.names())
    }

    @Test
    fun twoMastsOfOneNameStayTwo() {
        val far = gnb(2_215_400, 1, 50.182, 100)
        val named = MastJoin.named(listOf(one, far).byKey(), setOf(one.nodeKey, far.nodeKey), "Mill")
        assertEquals(listOf("Mill" to 50.177, "Mill" to 50.182), index(named.values).own!!.data!!.sites.map { it.name to it.lat })
    }

    @Test
    fun anAzimuthTheFileLacksKeepsTheCell() {
        val on = { azimuth: Int, column: String ->
            val data = CellFileParser.parse("tech;mcc;mnc;site;lat;lon;node;cell;gnb_bits;code;channel;area;azimuth\nNR;262;02;Mill;50.1775;8.73;2215319;202;24;655;628800;46457;$column\n")
            FileCellIndex.build(listOf(CellFiles.Entry("p", "plan.csv", 0, 0, enabled = true, network = null, data = data)), listOf(one.aimed(azimuth)))
        }
        val set = on(120, "")
        assertEquals(listOf(-1 to 120), set.collected.map { it.was!!.azimuth to it.now.azimuth })
        assertTrue(set.told.isEmpty())
        val met = RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", cellId = one.id, pci = 655, arfcn = 628_800)
        assertEquals("the modem's cell has it", 120, set.resolve(met, null, null)?.cell?.azimuth)
        assertEquals("the file has one by now", 1, on(120, "110").told.size)
        assertEquals("nothing set", 1, on(-1, "").told.size)
    }
}
