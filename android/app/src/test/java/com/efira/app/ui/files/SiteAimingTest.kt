package com.efira.app.ui.files

import com.efira.app.core.CellDetails
import com.efira.app.core.CellKey
import com.efira.app.core.CollectedCell
import com.efira.app.modem.CellRole
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SiteAimingTest {
    private val day = LocalDate.of(2026, 12, 26)

    private fun lte(number: Long, channel: Int, azimuth: Int = -1) = CollectedCell.ofItsOwnSite(
        RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", tac = 7, cellId = 700 * 256 + number, pci = 11, arfcn = channel), 24, day,
    )!!.placedAt(51.27, 6.52, 0).aimed(azimuth)

    private fun nr(number: Long, channel: Int, azimuth: Int = -1) = CollectedCell.ofItsOwnSite(
        RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", tac = 7, cellId = 9000L * 4096 + number, pci = 11, arfcn = channel), 24, day,
    )!!.placedAt(51.27, 6.52, 0).aimed(azimuth)

    private fun aiming(cells: List<CollectedCell>, estimates: Map<CellKey, Int> = emptyMap()): AimingSite {
        val on = FileCellIndex.build(emptyList(), cells).collected
        return AimingSite(on.first().site.mast, null, on, estimates.mapValues { (key, azimuth) -> CellDetails(key, azimuth = azimuth, last = day) })
    }

    private fun AimingSite.numbers(sector: AimingSite.Sector?) = nodes.flatMap { it.carriers }.flatMap { it.cells }.filter { it.key in sector!!.cells }.map { it.number }

    private fun AimingSite.cell(number: Long) = nodes.flatMap { it.carriers }.flatMap { it.cells }.first { it.number == number }

    /** Two whole carriers of LTE, one of NR, and two single cells of others. */
    private val site = listOf(lte(3, 6300), lte(10, 1801)) + (19L..21L).map { lte(it, 100) } + (201L..203L).map { nr(it, 636_000) }

    @Test
    fun aTurnGoesTheShortWay() {
        assertEquals(20f, AimingSite.shortest(350f, 10f), 0f)
        assertEquals(-20f, AimingSite.shortest(10f, 350f), 0f)
        assertEquals("after turns over the north", -10f, AimingSite.shortest(730f, 0f), 0f)
        assertEquals(10f, AimingSite.shortest(-370f, 0f), 0f)
    }

    @Test
    fun oneMoreSectorGoesWhereThereIsRoom() {
        assertEquals(0f, AimingSite.room(emptyList()), 0f)
        assertEquals(150f, AimingSite.room(listOf(30)), 0f)
        assertEquals("over the north", 60f, AimingSite.room(listOf(300)), 0f)
        assertEquals(270f, AimingSite.room(listOf(150, 30)), 0f)
        assertEquals("the widest gap is over the north", 0f, AimingSite.room(listOf(90, 180, 270)), 0f)
        assertEquals("two of one direction", 220f, AimingSite.room(listOf(40, 40)), 0f)
        assertEquals("not 232.5", 230f, AimingSite.room(listOf(0, 105)), 0f)
    }

    @Test
    fun aFingerTurnsByFiveDegrees() {
        val ray = aiming(listOf(lte(1, 100, azimuth = 127))).sectors.single()
        fun moved(vararg by: Float): Pair<Int, Float> {
            ray.grab()
            by.forEach(ray::drag)
            return (ray.degrees to ray.shown).also { ray.release() }
        }
        assertEquals("a tremble leaves what was set to the degree", 127 to 128f, moved(2f, -1f))
        val on = aiming(listOf(lte(1, 100, azimuth = 120))).sectors.single()
        on.grab()
        on.drag(2f)
        assertEquals("the ray is with the finger", 120 to 122f, on.degrees to on.shown)
        on.drag(1f)
        assertEquals(125 to 123f, on.degrees to on.shown)
        on.release()
        on.turnTo(358f)
        assertEquals("a tap on the map", 0, on.degrees)
        on.step(-1)
        assertEquals("the buttons go by one", 359, on.degrees)
        on.turnTo(1f)
        assertEquals(0, on.degrees)
    }

    @Test
    fun aSectorMayBeAllAround() {
        val round = com.efira.app.core.FileCell.ALL_ROUND
        val on = aiming(listOf(lte(1, 100), lte(2, 100, azimuth = round), lte(3, 100, azimuth = 90)))
        assertEquals(listOf(90 to false, 0 to true), on.sectors.map { it.degrees to it.round })
        assertTrue("nothing said yet", on.changes().isEmpty())
        val circle = on.sectors.last()
        on.pick(circle)
        on.toggle(on.cell(1))
        assertEquals(listOf(round), on.changes().values.toList())
        circle.turnTo(120f)
        assertEquals("a ray again", setOf(120), on.changes().values.toSet())
        circle.round = true
        on.add()
        assertEquals("a circle takes no room: a third on from 90", 210, on.sectors.last().degrees)
    }

    @Test
    fun cellsAreListedByNodeAndCarrier() {
        val nodes = aiming(site + lte(22, 1300)).nodes
        assertEquals(listOf(700L, 9000L), nodes.map { it.key.node })
        assertEquals(listOf("B20", "B3 · 1801", "B1", "B3 · 1300"), nodes[0].carriers.map { it.label })
        assertEquals(listOf(201L, 202L, 203L), nodes[1].carriers.single().cells.map { it.number })
    }

    @Test
    fun sectorsComeWithTheCellsOfOnePlaceInTheirCarriers() {
        val aiming = aiming(site)
        assertEquals("not the single ones", listOf(19L, 201L), aiming.numbers(aiming.picked))
        aiming.picked!!.step(30)
        aiming.add()
        assertEquals(listOf(20L, 202L) to 150, aiming.numbers(aiming.picked) to aiming.picked!!.degrees)
        aiming.add()
        assertEquals(listOf(21L, 203L) to 270, aiming.numbers(aiming.picked) to aiming.picked!!.degrees)
        aiming.toggle(aiming.cell(3))
        assertEquals(mapOf(19L to 30, 201L to 30, 20L to 150, 202L to 150, 21L to 270, 203L to 270, 3L to 270), aiming.changes().mapKeys { (key, _) -> key.number })
        aiming.add()
        assertEquals("none are left that likely look one way", emptyList<Long>(), aiming.numbers(aiming.picked))
    }

    private val CellKey.number: Long get() = if (id >= 9000L * 4096) id % 4096 else id % 256

    @Test
    fun twoOfThreeCellsTellNothing() {
        val aiming = aiming(listOf(lte(19, 100), lte(20, 100), lte(9, 1801), lte(10, 1801), lte(1, 6300), lte(3, 6300)))
        assertTrue(aiming.picked!!.cells.isEmpty())
        assertTrue("a number is left out", aiming((listOf(1L, 2L, 4L)).map { lte(it, 100) }).picked!!.cells.isEmpty())
        assertEquals("but the only cell there is", listOf(19L), aiming(listOf(lte(19, 100))).let { it.numbers(it.picked) })
    }

    @Test
    fun aSectorStartsWhereThePhoneThinksItLooks() {
        val estimates = mapOf(lte(19, 100).key to 350, nr(201, 636_000).key to 20)
        val aiming = aiming(site, estimates)
        assertEquals(5, aiming.picked!!.degrees)
        assertEquals("a whole ten, as antennas are set", 30, aiming(site, mapOf(lte(19, 100).key to 20, nr(201, 636_000).key to 34)).picked!!.degrees)
    }

    @Test
    fun aCellIsInOneSectorOnly() {
        val aiming = aiming(site)
        val first = aiming.picked!!
        aiming.add()
        aiming.toggle(aiming.cell(19))
        assertEquals(listOf(201L), aiming.numbers(first))
        assertEquals(listOf(19L, 20L, 202L), aiming.numbers(aiming.picked))
        aiming.toggle(aiming.cell(19))
        assertNull(aiming.sectorOf(lte(19, 100).key))
        assertTrue("not offered again once taken out", aiming.likely.isEmpty())
    }

    @Test
    fun whatWasSaidBeforeIsThere() {
        val aiming = aiming(site.map { if (it.cell in 19L..21L) it.aimed(((it.cell - 19) * 120).toInt()) else it })
        assertEquals(listOf(0, 120, 240), aiming.sectors.map { it.degrees })
        assertTrue("nothing is changed by opening it", aiming.changes().isEmpty())
        assertEquals("cells met since", setOf(201L, 202L, 203L), aiming.likely.keys.map { it.number }.toSet())
        aiming.addLikely()
        assertEquals(mapOf(201L to 0, 202L to 120, 203L to 240), aiming.changes().mapKeys { (key, _) -> key.number })
    }

    @Test
    fun aRemovedSectorTakesItsDirectionsBack() {
        val aiming = aiming(site.map { if (it.cell == 19L) it.aimed(40) else it })
        val gone = aiming.picked!!
        aiming.remove()
        assertNull(aiming.picked)
        assertEquals("still to be seen going", listOf(gone) to emptyList<AimingSite.Sector>(), aiming.drawn to aiming.sectors)
        aiming.gone(gone)
        assertTrue(aiming.drawn.isEmpty())
        assertEquals(mapOf(19L to -1), aiming.changes().mapKeys { (key, _) -> key.number })
        aiming.toggle(aiming.cell(10))
        assertEquals("a cell tapped then has a sector of its own", listOf(10L), aiming.numbers(aiming.picked))
    }
}
