package com.efira.app.modem

import com.efira.app.core.CellTech
import com.efira.app.core.NodeKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SiteFinderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val node = NodeKey(262_002, CellTech.LTE, 1000, 0)
    private val gnb = NodeKey(262_002, CellTech.NR, 46_499, 22)

    private fun sight(north: Int, distanceM: Double? = 500.0, cell: Long = 256_001) = Sight(cell, 51.0 + north / 1000.0, 6.5, -90.25, distanceM)

    @Test
    fun itGoesOnFromWhatItHasKept() {
        val finder = SiteFinder(folder.root)
        val first = finder.add(node, listOf(sight(0), sight(5)))!!
        assertNull("nothing new at a place it knows", finder.add(node, listOf(sight(5))))
        assertNotNull(finder.add(gnb, listOf(sight(3, null))))
        assertEquals(setOf("262002-enb-1000", "262002-gnb22-46499"), folder.root.list()!!.toSet())
        val later = SiteFinder(folder.root)
        val same = later.place(node)!!
        assertTrue(Geo.distance(first.lat, first.lon, same.lat, same.lon) < 1)
        assertTrue("a new place makes it surer", later.add(node, listOf(sight(0), sight(5), sight(9), Sight(256_002, 51.004, 6.52, null, 1300.0)))!!.radiusM < first.radiusM)
    }

    @Test
    fun aDistanceWhereThereWasNoneIsNew() {
        val finder = SiteFinder(folder.root)
        finder.add(node, listOf(sight(0, null), sight(5)))
        assertNotNull(finder.add(node, listOf(sight(0, 400.0))))
    }

    @Test
    fun aPartTakesWhatIsKeptOfItsCells() {
        val finder = SiteFinder(folder.root)
        val part = node.copy(part = 5)
        finder.add(node, listOf(sight(0), sight(5), sight(20, cell = 256_009), sight(25, cell = 256_009)))
        val alone = finder.place(node, setOf(256_009))!!
        finder.move(node, part, setOf(256_009))
        assertEquals(alone.lat, SiteFinder(folder.root).place(part)!!.lat, 1e-4)
        assertNull("none of them is left", finder.place(node, setOf(256_009)))
        assertNotNull(finder.place(node))
        finder.move(part, node, setOf(256_009))
        assertNull(finder.place(part))
        assertNotNull(finder.place(node, setOf(256_009)))
    }

    @Test
    fun itForgets() {
        val finder = SiteFinder(folder.root)
        for (each in listOf(node, gnb)) finder.add(each, listOf(sight(0)))
        finder.keep(setOf(gnb))
        assertNull(finder.place(node))
        assertNotNull(finder.place(gnb))
        finder.keep(emptySet())
        assertEquals(0, folder.root.list()!!.size)
        assertNull(SiteFinder(folder.root).place(gnb))
    }

    /** Seen from [seen] places east of it, a mast at 51.0, 6.5. */
    private fun passing(cell: Long, vararg seen: Pair<Double, Double>) =
        seen.map { (lat, lon) -> Sight(cell, lat, lon, null, Geo.distance(lat, lon, 51.0, 6.5)) }

    @Test
    fun nodesOfOneMastArePlacedTogether() {
        val finder = SiteFinder(folder.root)
        val alone = finder.add(node, passing(256_001, 51.004 to 6.5, 51.008 to 6.5))!!
        val both = finder.add(gnb, passing(9, 51.0 to 6.508, 51.002 to 6.512), setOf(node, gnb))!!
        assertTrue("on a line by itself, crossed by the other's", both.radiusM < alone.radiusM)
        assertTrue(Geo.distance(both.lat, both.lon, 51.0, 6.5) < 60)
    }

    @Test
    fun nodesThatDoNotAgreeStandWhereTheSurestDoes() {
        val finder = SiteFinder(folder.root)
        val here = finder.add(node, passing(256_001, 51.004 to 6.5, 51.0 to 6.508, 50.996 to 6.5, 51.0 to 6.492))!!
        // Rings of 300 m about places 20 km away: another mast's.
        finder.add(gnb, listOf(51.2 to 6.5, 51.205 to 6.5, 51.2 to 6.51, 51.195 to 6.49).map { (lat, lon) -> Sight(9, lat, lon, null, 300.0) })
        val both = finder.place(setOf(node, gnb))!!
        assertTrue(both.usable)
        assertTrue(Geo.distance(both.lat, both.lon, here.lat, here.lon) < 1 || both.radiusM < here.radiusM)
    }
}
