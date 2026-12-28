package com.efira.app.modem

import com.efira.app.core.CellKey
import com.efira.app.core.CellTech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class AntennaDirectionTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val lat = 50.5
    private val lon = 10.5

    /** A spot [metres] from the site towards [degrees]. */
    private fun spot(degrees: Number, metres: Double = 800.0): LatLon {
        val angle = Math.toRadians(degrees.toDouble())
        return LatLon(lat + cos(angle) * metres / 111_195, lon + sin(angle) * metres / (111_195 * cos(Math.toRadians(lat))))
    }

    private fun of(spots: List<LatLon>, accuracyM: Int = 0) = AntennaDirection.of(spots, lat, lon, accuracyM)

    @Test
    fun itIsTheMiddleOfWhatWasSeen() {
        assertEquals(120, of((80..160 step 10).map { spot(it) }))
        assertEquals("over north", 0, of((-40..40 step 10).map { spot(it) }))
    }

    @Test
    fun itIsAnAzimuthAntennasAreSetTo() {
        assertEquals(130, of((87..167 step 10).map { spot(it) }))
        assertEquals("over north", 0, of((-44..36 step 10).map { spot(it) }))
        val usual = mapOf(0 to 0, 4 to 0, 5 to 5, 6 to 10, 120 to 120, 124 to 120, 125 to 125, 127 to 130, 354 to 350, 355 to 355, 356 to 0, 359 to 0)
        assertEquals(usual, usual.mapValues { (degrees, _) -> AntennaDirection.usual(degrees) })
        assertTrue((0..359).map(AntennaDirection::usual).all { it in 0..359 && it % 5 == 0 })
    }

    @Test
    fun aNarrowViewTellsNothing() {
        assertNull("a road along one edge", of((80..130 step 5).map { spot(it) }))
        assertNull("too few spots", of(listOf(80, 110, 150).map { spot(it) }))
        assertNull("one stray spot makes no arc", of((80..120 step 4).map { spot(it) } + spot(200)))
        assertNull("heard all around", of((0..350 step 10).map { spot(it) }))
        assertNull(of(emptyList()))
    }

    @Test
    fun spotsUnderTheAntennaAndFarOutAreLeftOut() {
        val seen = (80..160 step 10).map { spot(it) }
        assertEquals(120, of(seen + listOf(spot(300, 40.0), spot(310, 60.0), spot(290, 9_000.0))))
        // A site that may stand 300 m off says nothing of a spot 800 m away.
        assertNull(of(seen, accuracyM = 300))
        assertEquals(120, of((80..160 step 10).map { spot(it, 1_500.0) }, accuracyM = 300))
    }

    @Test
    fun spotsAreKeptOnceAndSpreadOut() {
        val keeper = SpotKeeper(folder.root)
        val key = CellKey(262_002, CellTech.LTE, 40_020L * 256 + 8)
        fun sight(at: LatLon) = Sight(key.id, at.lat, at.lon, -90.0, null)
        assertTrue(keeper.add(key, (80..160 step 10).map { sight(spot(it)) }))
        assertFalse("the same way again", keeper.add(key, (80..160 step 10).map { sight(spot(it, 810.0)) }))
        val other = key.copy(id = key.id + 1)
        keeper.add(other, listOf(sight(spot(200))))
        val again = SpotKeeper(folder.root)
        assertEquals(9 to 1, again.of(key).size to again.of(other).size)
        assertEquals(120, of(again.of(key)))
        again.forget(listOf(key))
        assertEquals(0 to 1, SpotKeeper(folder.root).let { it.of(key).size to it.of(other).size })
        // A long halt's surroundings do not push out what was seen elsewhere.
        val crowd = (0 until 200).fold((80..160 step 10).map { spot(it, 2_000.0) }) { all, at -> SpotKeeper.add(all, spot(118 + at % 5, 300.0 + at)) }
        assertTrue(crowd.size <= SpotKeeper.MOST)
        assertNotNull(of(crowd))
        assertTrue(abs(of(crowd)!! - 120) < 5)
        again.clear()
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }
}
