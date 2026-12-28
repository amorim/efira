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

class CollectedCellsTest {
    private val day = LocalDate.of(2026, 12, 16)

    private fun cell(tech: CellTech, id: Long, site: String = "Old mill", bits: Int = 24) = CollectedCell(
        tech, "262", "02", 12_345, id, bits, code = 103, channel = if (tech == CellTech.NR) 156_510 else 1300, azimuth = -1, name = "", site = site, operator = "Acme",
        address = "Main street 1; yard", lat = 50.123456789, lon = 10.654321, first = day, last = day.plusDays(1), description = "Rooftop",
    )

    @Test
    fun aFileOfThemIsReadBackAndIsACellFile() {
        val cells = listOf(cell(CellTech.NR, (40_000L shl 14) or 213, bits = 22), cell(CellTech.LTE, 10_000L * 256 + 2, site = "The \"tower\""))
        val text = StringBuilder().also { out -> CollectedCells.write(out, cells) { if (it.tech == CellTech.LTE) "changed" else "new" } }.toString()
        assertEquals(
            "NR;262;02;Acme;Old mill;\"Main street 1; yard\";Rooftop;50.123457;10.654321;;12345;40000;213;22;103;156510;n28;;;;;;new;2026-12-16;2026-12-17", text.lines()[1],
        )
        val back = CollectedCells.read(text.lineSequence())
        assertTrue(back.zip(cells).all { (read, written) -> read.saysAs(written) && read.first == written.first && read.last == written.last })
        val data = CellFileParser.parse(text)
        assertEquals(2, data.cellCount)
        val nr = data.sites.first { it.name == "Old mill" }.cells.single()
        assertEquals(cells[0].id, nr.id)
        assertEquals(listOf(40_000L, 213L, 103L, 156_510L), listOf(nr.node, nr.cell, nr.code.toLong(), nr.channel.toLong()))
        assertEquals("Main street 1; yard", data.sites.first { it.name == "Old mill" }.address)
        assertEquals("Rooftop", data.sites.first { it.name == "Old mill" }.description)
    }

    @Test
    fun allRoundIsWrittenAsAWord() {
        val round = cell(CellTech.LTE, 513).aimed(FileCell.ALL_ROUND)
        val text = StringBuilder().also { out -> CollectedCells.write(out, listOf(round), joins = true) { "new" } }.toString()
        assertTrue(";omni;" in text)
        assertTrue(CollectedCells.read(text.lineSequence()).single().saysAs(round))
        assertEquals(FileCell.ALL_ROUND, CellFileParser.parse(text).sites.single().cells.single().azimuth)
    }

    @Test
    fun aRowThatIsNotWholeIsLeftOut() {
        val text = StringBuilder().also { out -> CollectedCells.write(out, listOf(cell(CellTech.LTE, 513))) { "new" } }.toString()
        assertEquals(1, CollectedCells.read((text + "LTE;262;02;;X;;1.0\n\n").lineSequence()).size)
        assertTrue(CollectedCells.read(emptySequence()).isEmpty())
    }

    @Test
    fun aPlaceMayBeApproximateOrNotKnown() {
        val cells = listOf(cell(CellTech.LTE, 513).placedAt(51.27, 6.52, 140), cell(CellTech.LTE, 514).placedAt(Double.NaN, Double.NaN, 0))
        val text = StringBuilder().also { out -> CollectedCells.write(out, cells) { "new" } }.toString()
        val back = CollectedCells.read(text.lineSequence())
        assertEquals(listOf(140, 0), back.map { it.accuracyM })
        assertEquals(listOf(true, false), back.map { it.placed })
        assertEquals(listOf(false, false), back.map { it.exact })
        assertTrue(back.zip(cells).all { (read, written) -> read.saysAs(written) })
        val data = CellFileParser.parse(text)
        assertEquals("as a file it says so too", 140, data.sites.single().accuracyM)
        assertEquals(mapOf(SkipReason.NO_PLACE to 1), data.skipped)
    }

    @Test
    fun aPlaceIsToldWhenItSaysSomethingNew() {
        val nowhere = cell(CellTech.LTE, 513).placedAt(Double.NaN, Double.NaN, 0)
        fun found(north: Double, radius: Double, measured: Boolean = true) = WorkedOutPlace(51.27 + north / 111_195, 6.52, radius, measured)
        assertNull("too unsure for the map", nowhere.foundAt(found(0.0, 900.0)))
        assertNull("a guess by the level", nowhere.foundAt(found(0.0, 200.0, measured = false)))
        val first = nowhere.foundAt(found(0.0, 400.0))!!
        assertEquals(400, first.accuracyM)
        assertNull("hardly another", first.foundAt(found(40.0, 380.0)))
        assertEquals("elsewhere", 380, first.foundAt(found(150.0, 380.0))?.accuracyM)
        assertEquals("surer", 200, first.foundAt(found(10.0, 200.0))?.accuracyM)
        assertEquals("not to be trusted any more", false, first.foundAt(found(0.0, 1_200.0))?.placed)
    }

    @Test
    fun aCellOfItsOwnSiteIsNamedByItsNode() {
        fun of(rat: Rat, id: Long, mcc: String? = "262") = CollectedCell.ofItsOwnSite(RadioCell(rat, CellRole.PRIMARY, mcc, "02", tac = 7, cellId = id, pci = 5, arfcn = 1300), 22, day)
        assertEquals(listOf("eNB 2", 1L), of(Rat.LTE, 513)!!.let { listOf(it.site, it.cell) })
        assertEquals(listOf("gNB 40000", 213L), of(Rat.NR, (40_000L shl 14) or 213)!!.let { listOf(it.site, it.cell) })
        assertNull(of(Rat.GSM, 513))
        assertNull(of(Rat.LTE, 513, mcc = null))
        // Its neighbour on the site tells the rest.
        val known = cell(CellTech.LTE, 514)
        val beside = of(Rat.LTE, 513)!!.beside(known)
        assertEquals(listOf("Old mill", "Acme", 50.123456789), listOf(beside.site, beside.operator, beside.lat))
        assertEquals(listOf(5, 7), listOf(beside.code, beside.area))
    }

    private fun lte(cell: Long, pci: Int) = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", tac = 7, cellId = 256 + cell, pci = pci, arfcn = 1300)

    @Test
    fun aLaterDayHasTheLastWord() {
        val site = FileCellIndex.Lacking.Site
        fun Map<CellKey, CollectedCell>.seen() = values.map { "${it.cell}: PCI ${it.code}, ${it.first.dayOfMonth}–${it.last.dayOfMonth}" }
        val first = CollectedCells.after(emptyMap(), lte(1, 11), day, site, 24)
        assertEquals(listOf("1: PCI 11, 16–16"), first.seen())
        val later = CollectedCells.after(first, lte(1, 12), day.plusDays(2), site, 24)
        assertEquals("another PCI", listOf("1: PCI 12, 16–18"), later.seen())
        assertEquals("an older log", listOf("1: PCI 12, 14–18"), CollectedCells.after(later, lte(1, 11), day.minusDays(2), site, 24).seen())
        assertTrue("the same again", CollectedCells.after(later, lte(1, 12), day.plusDays(1), site, 24) === later)
        // As a file has it: gone, unless something else was seen since.
        val nothing = FileCellIndex.Lacking.Nothing
        assertTrue(CollectedCells.after(later, lte(1, 11), day, nothing, 24) === later)
        assertTrue(CollectedCells.after(later, lte(1, 11), day.plusDays(2), nothing, 24).isEmpty())
        assertTrue(CollectedCells.after(later, lte(2, 13), day, FileCellIndex.Lacking.Unclear, 24) === later)
    }

    @Test
    fun oneNumberMayBeSeveralMasts() {
        fun of(cell: Long, mnc: String) = CollectedCell.ofItsOwnSite(RadioCell(Rat.LTE, CellRole.PRIMARY, "262", mnc, tac = 7, cellId = 218_088L * 256 + cell, pci = 5, arfcn = 350), 24, day)!!
        val masts = listOf(1L, 6L, 7L, 24L).map { of(it, "23") }
        assertEquals(listOf("eNB 218088 (1–6)", "eNB 218088 (1–6)", "eNB 218088 (7–12)", "eNB 218088 (19–24)"), masts.map { it.site })
        assertEquals(listOf(1, 1, 2, 4), masts.map { it.nodeKey.part })
        assertEquals("one elsewhere", listOf("eNB 218088", "eNB 218088"), listOf(of(1, "02"), of(7, "02")).map { it.site })
        assertEquals(of(1, "02").nodeKey, of(7, "02").nodeKey)
    }

    @Test
    fun aSitesCellsStandTogether() {
        val site = FileCellIndex.Lacking.Site
        val one = CollectedCells.after(emptyMap(), lte(1, 11), day, site, 24).mapValues { it.value.placedAt(51.27, 6.52, 90) }
        val two = CollectedCells.after(one, lte(2, 12), day, site, 24)
        assertEquals(listOf(90, 90), two.values.map { it.accuracyM })
        // The network's gNBs turn out to be shorter than taken at first: another site, at the same place.
        val nr = RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", tac = 7, cellId = (40_000L shl 14) or 213, pci = 5, arfcn = 156_510)
        val split = CollectedCells.after(emptyMap(), nr, day, site, 24).mapValues { it.value.placedAt(51.3, 6.5, 70) }
        assertEquals(listOf("gNB 40000", 51.3, 70), CollectedCells.after(split, nr, day, site, 22).values.single().let { listOf(it.site, it.lat, it.accuracyM) })
    }

    @Test
    fun oneCarrierHasSeveralNumbers() {
        assertTrue("band 38 as band 41 numbers it", CollectedCells.sameCarrier(CellTech.LTE, 37_900, 40_540))
        assertFalse(CollectedCells.sameCarrier(CellTech.LTE, 1300, 1301))
        assertTrue("the carrier's middle and its SSB", CollectedCells.sameCarrier(CellTech.NR, 643_334, 641_760))
        assertFalse("n28 and n78", CollectedCells.sameCarrier(CellTech.NR, 156_510, 628_800))
        assertFalse("not in the file", CollectedCells.sameCarrier(CellTech.LTE, -1, 1300))
    }

    @Test
    fun whatElseIsKnownOfThemIsWrittenBesideThem() {
        val nr = cell(CellTech.NR, (40_000L shl 14) or 213, bits = 22)
        val lte = cell(CellTech.LTE, 10_000L * 256 + 2)
        val details = mapOf(
            nr.key to CellDetails(nr.key, Prevailing(100_000, 9), Prevailing(8, 9), 243, day),
            lte.key to CellDetails(lte.key, Prevailing(1_400, 9), Prevailing(2, 1), -1, day),
        )
        val text = StringBuilder().also { out -> CollectedCells.write(out, listOf(nr, lte), details = details::get) { "known" } }.toString()
        assertEquals(listOf(";;;100;8;243;known;", ";;;1.4;;;known;"), text.lines().drop(1).filter { it.isNotEmpty() }.map { it.substringAfter(if ("n28" in it) "n28" else "B3").substringBefore("2026") })
        // As a cell file it has the width and the ports; the estimate is not taken for an azimuth.
        val back = CellFileParser.parse(text).sites.flatMap { it.cells }.associateBy { it.tech }
        assertEquals(listOf(100_000, 8, -1), back.getValue(CellTech.NR).let { listOf(it.widthKhz, it.ports, it.azimuth) })
        assertEquals(listOf(1_400, -1, -1), back.getValue(CellTech.LTE).let { listOf(it.widthKhz, it.ports, it.azimuth) })
        assertEquals(2, CollectedCells.read(text.lineSequence()).size)
    }

    @Test
    fun whatThePersonHasSaidStays() {
        val site = FileCellIndex.Lacking.Site
        val one = CollectedCells.after(emptyMap(), lte(1, 11), day, site, 24).mapValues { it.value.called("Mill").aimed(120) }
        val met = CollectedCells.after(one, lte(1, 12), day.plusDays(1), site, 24)
        assertEquals(listOf("Mill", 120, 12), met.values.single().let { listOf(it.site, it.azimuth, it.code) })
        val two = CollectedCells.after(met, lte(2, 13), day, site, 24)
        assertEquals("the name is the site's, the azimuth the cell's", listOf("Mill" to 120, "Mill" to -1), two.values.map { it.site to it.azimuth })
        assertEquals(listOf("eNB 1", null), one.values.single().called(null).let { listOf(it.site, it.named) })
        // The cell is as the file has it, but for the azimuth: the index says when that is there too.
        val same = CollectedCells.after(met, lte(1, 11), day.plusDays(3), FileCellIndex.Lacking.Nothing, 24)
        assertEquals(listOf(11, 120), same.values.single().let { listOf(it.code, it.azimuth) })
        // The network's gNBs turn out to be shorter than taken at first.
        val nr = RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", tac = 7, cellId = (40_000L shl 14) or 213, pci = 5, arfcn = 156_510)
        val split = CollectedCells.after(emptyMap(), nr, day, site, 24).mapValues { it.value.called("Mill").aimed(240) }
        assertEquals(listOf("Mill", "Mill", 240, 22), CollectedCells.after(split, nr, day, site, 22).values.single().let { listOf(it.site, it.named, it.azimuth, it.gnbBits) })
    }

    @Test
    fun anAzimuthOfAFileIsNotThePersons() {
        val filed = cell(CellTech.LTE, 513)
        val kept = mapOf(filed.key to CollectedCell(filed.tech, "262", "02", 7, filed.id, 24, 5, 1300, 120, "", "Mill", null, null, 51.0, 6.0, day, day))
        val met = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", tac = 7, cellId = filed.id, pci = 5, arfcn = 1300)
        assertTrue(CollectedCells.after(kept, met, day, FileCellIndex.Lacking.Nothing, 24).isEmpty())
        assertEquals(-1, CollectedCells.after(kept, met, day, FileCellIndex.Lacking.Cell(filed, known = true), 24).values.single().azimuth)
    }

    @Test
    fun aNameAndAnAzimuthAreKept() {
        val cells = listOf(cell(CellTech.LTE, 513).called("The \"old\" mill; north").aimed(5))
        val kept = StringBuilder().also { out -> CollectedCells.write(out, cells, joins = true) { "new" } }.toString()
        val back = CollectedCells.read(kept.lineSequence()).single()
        assertTrue(back.saysAs(cells[0]))
        assertEquals("The \"old\" mill; north", back.named)
        val shared = StringBuilder().also { out -> CollectedCells.write(out, cells) { "new" } }.toString()
        assertEquals(listOf("The \"old\" mill; north", 5), CellFileParser.parse(shared).sites.single().let { listOf(it.name, it.cells.single().azimuth) })
    }
}
