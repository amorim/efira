package com.efira.app.map

import com.efira.app.core.TrackMetric
import com.efira.app.modem.LatLon
import com.efira.app.modem.Rat
import com.efira.app.modem.Sample
import com.efira.app.modem.log.Timed
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarTripTest {
    /** One fix per second, about 11 m apart heading north. */
    private fun walk(count: Int, from: Long = 0): List<Timed<LatLon>> = List(count) { Timed(from + it * 1_000L, LatLon(50.44 + it * 0.0001, 30.52)) }

    private fun sample(at: Long, cell: Long?, rsrp: Double?, sinr: Double? = null, rat: Rat = Rat.LTE, nrRsrp: Double? = null, nrSinr: Double? = null, rssi: Double? = null) = Sample(
        at = at, cellId = cell, rsrp = rsrp, rsrq = null, sinr = sinr, rssi = rssi, s1Rsrp = null, s1Sinr = null, s1Rssi = null,
        pusch = null, down = null, up = null, rbs = null, mods = null, ulMods = null, ranks = null, nrRsrp = nrRsrp, nrSinr = nrSinr, rat = rat,
    )

    @Test
    fun theDriveIsWhatTheReadingsBetweenItsEndsSay() {
        // A reading a second for a minute: 40 s at −80 on one cell, 20 s at −110 on another; one before the drive.
        val samples = listOf(sample(-5_000, 7, -60.0)) + List(60) { sample(it * 1_000L, if (it < 40) 1 else 2, if (it < 40) -80.0 else -110.0, sinr = 10.0) }
        val trip = CarTrip.of(walk(61), mapOf(0 to samples), 0, 60_000)
        val sim = trip.sims.getValue(0)
        assertEquals(60_000, sim.servedMs)
        assertEquals(0, sim.lostMs)
        assertEquals(1, sim.handovers)
        assertEquals(-90.0, sim.level!!, 0.001)
        assertEquals(10.0, sim.quality!!, 0.001)
        assertEquals(-110.0, sim.worst!!, 0.001)
        assertEquals(0, sim.nrMs)
        assertEquals(40_000, sim.levelMs[Rat.LTE.ordinal][-80 - CarTrip.LEVEL_LOW])
        assertEquals(20_000, sim.levelMs[Rat.LTE.ordinal][-110 - CarTrip.LEVEL_LOW])
        // Sixty steps of about 11.1 m.
        assertEquals(667.0, trip.metres, 3.0)
    }

    @Test
    fun gsmHasItsTimeAtEachLevelButNoPartInTheMean() {
        // Thirty seconds on LTE at −100, then thirty on GSM at an RxLev of −70.
        val samples = List(60) { if (it < 30) sample(it * 1_000L, 1, -100.0) else sample(it * 1_000L, 2, null, rat = Rat.GSM, rssi = -70.0) }
        val sim = CarTrip.of(emptyList(), mapOf(0 to samples), 0, 60_000).sims.getValue(0)
        assertEquals(30_000, sim.levelMs[Rat.GSM.ordinal][-70 - CarTrip.LEVEL_LOW])
        assertEquals(-100.0, sim.level!!, 0.001)
        assertEquals(-100.0, sim.worst!!, 0.001)
    }

    @Test
    fun aGapInTheReadingsIsTimeWithoutServiceAndTheLegIsNr() {
        // Ten seconds on LTE with an NR leg, then nothing for forty, then ten on LTE alone.
        val samples = List(10) { sample(it * 1_000L, 1, -100.0, nrRsrp = -85.0, nrSinr = 20.0) } + List(10) { sample(50_000 + it * 1_000L, 1, -100.0, sinr = 5.0) }
        val sim = CarTrip.of(emptyList(), mapOf(1 to samples), 0, 60_000).sims.getValue(1)
        // The last reading before the gap covers ModemTrack.SERVE_REACH_MS of it.
        assertEquals(9_000 + ModemTrack.SERVE_REACH_MS + 10_000, sim.servedMs)
        assertEquals(60_000 - sim.servedMs, sim.lostMs)
        assertEquals(0, sim.handovers)
        assertEquals(9_000 + ModemTrack.SERVE_REACH_MS, sim.nrMs)
        // While there is a leg, its level is the SIM's, as on the map track.
        assertTrue(sim.levelMs[Rat.NR.ordinal][-85 - CarTrip.LEVEL_LOW] > 0)
        assertEquals(10_000, sim.levelMs[Rat.LTE.ordinal][-100 - CarTrip.LEVEL_LOW])
    }

    @Test
    fun theReadingStandingWhenTheDriveBeganCountsFromItsStart() {
        // NR throughout: a reading 0.4 s before the drive, then one per second from 0.6 s. The 20 s drive is all NR,
        // with no time without service; the starting cell and the next one make a handover.
        val samples = listOf(sample(-400, 1, -90.0, rat = Rat.NR)) + List(20) { sample(600 + it * 1_000L, 2, -95.0, rat = Rat.NR) }
        val sim = CarTrip.of(emptyList(), mapOf(0 to samples), 0, 20_000).sims.getValue(0)
        assertEquals(20_000, sim.servedMs)
        assertEquals(0, sim.lostMs)
        assertEquals(20_000, sim.nrMs)
        assertEquals(1, sim.handovers)
        assertEquals(600, sim.levelMs[Rat.NR.ordinal][-90 - CarTrip.LEVEL_LOW])

        // A reading older than ModemTrack.SERVE_REACH_MS no longer counts: the time until the next is without service.
        val stale = listOf(sample(-ModemTrack.SERVE_REACH_MS - 1_000, 1, -90.0, rat = Rat.NR)) + List(18) { sample(2_000 + it * 1_000L, 2, -95.0, rat = Rat.NR) }
        val late = CarTrip.of(emptyList(), mapOf(0 to stale), 0, 20_000).sims.getValue(0)
        assertEquals(2_000, late.lostMs)
        assertEquals(18_000, late.nrMs)
        assertEquals(0, late.handovers)
        assertEquals(-95.0, late.worst!!, 0.001)
    }

    @Test
    fun aSimWithNoReadingHasNoNumbers() {
        val sim = CarTrip.of(emptyList(), mapOf(0 to emptyList()), 0, 30_000).sims.getValue(0)
        assertEquals(0, sim.servedMs)
        assertEquals(30_000, sim.lostMs)
        assertNull(sim.level)
        assertNull(sim.worst)
    }

    @Test
    fun theDotsWrittenAgainAreTheTracksOwnAndMovedAsideStandLeftOfTheWay() {
        val places = walk(20)
        val samples = List(20) { sample(it * 1_000L, if (it < 12) 1 else 2, if (it < 8) -85.0 else -110.0) }
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, { value, _ -> if (value >= -95) 0xFF20A040.toInt() else 0xFFC03030.toInt() }, 0xFF808080.toInt())
        assertEquals(JSONObject(view.dots).toString(), JSONObject(view.points.dots()).toString())

        // Heading north, left is west, by about 10 m (a degree of longitude is 70.9 km there).
        val left = view.points.aside(10.0)
        for (index in 0 until left.size) {
            assertEquals(view.points.lat[index], left.lat[index], 1e-7)
            assertEquals(-10.0 / 70_900.0, left.lon[index] - view.points.lon[index], 2e-6)
        }
        // The handover mark moves with its dot.
        val mark = JSONObject(left.marks(view.marks)).getJSONArray("features")
        assertEquals(1, mark.length())
        val at = mark.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(left.lon[12], at.getDouble(0), 1e-9)
        assertEquals(left.lat[12], at.getDouble(1), 1e-9)
        assertNotNull(JSONObject(view.points.aside(-10.0).dots()))
    }
}
