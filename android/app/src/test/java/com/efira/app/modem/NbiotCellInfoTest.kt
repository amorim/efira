package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The broadcast of a geostationary NB-IoT cell (901-98, band 256). */
class NbiotCellInfoTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun broadcast(pdu: String): L3Message = L3.lteRrcMessage(1, 0, 2, "BCCH-DL-SCH-NB", hex(pdu), null, null)

    private val sib1 = "405550c80a621f460094706000ff2e02701b02aca13200000000"
    private val sib2 = "0002403e7fca6950f10cbb82005d8850406196eec01c1a00e000"
    private val sib31 = "002146c0f9b369657c2577d28829ffd88004dfb77fe1316600238000e8980000"

    @Test
    fun theBlocksFillTheCell() {
        val tracker = NbiotCellTracker(decoder::decode)
        assertTrue(tracker.on(broadcast(sib1)))
        // Read again, a block changes nothing.
        assertFalse(tracker.on(broadcast(sib1)))
        assertTrue(tracker.on(broadcast(sib2)))
        assertTrue(tracker.on(broadcast(sib31)))
        val cell = tracker.snapshot().getValue(1)
        assertEquals(304003L, cell.cellId)
        assertEquals(-140, cell.leastRsrp)
        assertEquals(true, cell.barred)
        assertEquals(false, cell.barredNtn)
        assertEquals(50, cell.nrsPower)
        assertEquals(48, cell.nprachSubcarriers)
        assertEquals(16, cell.nprachRepetitions)
        val satellite = cell.satellite!!
        assertEquals(550, satellite.offsetMs)
        assertEquals(240, satellite.validS)
        assertEquals(256.6, satellite.feederMs!!, 0.1)
        assertEquals(38_467_000.0, satellite.feederM!!, 5_000.0)
        // The ground station is in the north too: it goes away as the satellite sinks south.
        assertEquals(8.4, satellite.feederRecedingMs!!, 0.3)
    }

    @Test
    fun anotherCellsSib1DropsTheSatellite() {
        val tracker = NbiotCellTracker(decoder::decode)
        tracker.on(broadcast(sib1))
        tracker.on(broadcast(sib31))
        // The same block with the cell identity's last bit turned.
        val other = hex(sib1).also { it[11] = (it[11].toInt() xor 0x20).toByte() }
        val changed = L3.lteRrcMessage(1, 0, 2, "BCCH-DL-SCH-NB", other, null, null)
        assertTrue(L3.nbiotSib1(other)!!.cellId != 304003L)
        assertTrue(tracker.on(changed))
        assertNull(tracker.snapshot().getValue(1).satellite)
    }

    /** What a part of a log takes along: of the last cell alone, and each block once. */
    @Test
    fun onlyTheLastCellsBlocksTellOfIt() {
        val other = L3.lteRrcMessage(1, 0, 2, "BCCH-DL-SCH-NB", hex(sib1).also { it[11] = (it[11].toInt() xor 0x20).toByte() }, null, null)
        val (one, two, three) = listOf(sib1, sib2, sib31).map(::broadcast)
        val again = broadcast(sib31)
        assertEquals(listOf(one, two, again), NbiotCellTracker.telling(listOf(one, two, three, again), decoder::decode))
        assertEquals(listOf(other), NbiotCellTracker.telling(listOf(one, three, other), decoder::decode))
        assertEquals(emptyList<L3Message>(), NbiotCellTracker.telling(emptyList(), decoder::decode))
    }

    @Test
    fun theSatelliteStandsOverTheEquator() {
        val orbit = SatelliteOrbit.ofStateVectors(listOf(31903141, 5751383, -744950), listOf(-40, 19, -1161))!!
        assertEquals(10.22, orbit.longitude, 0.01)
        assertEquals(-1.32, orbit.latitude, 0.01)
        assertEquals(35_776_000.0, orbit.altitude, 1_000.0)
        assertEquals("GEO", orbit.kind)
        assertEquals("EchoStar XXI", Satellite.geostationary(256, orbit))
        assertNull(Satellite.geostationary(255, orbit))
        // From below it straight up; from Berlin a little west of south, 30° up at most.
        assertEquals(90.0, orbit.from(LatLon(orbit.latitude, orbit.longitude)).elevation, 0.1)
        val berlin = orbit.from(LatLon(52.52, 13.405))
        assertEquals(184.0, berlin.azimuth, 1.0)
        assertEquals(28.7, berlin.elevation, 0.5)
        assertEquals(38_700_000.0, berlin.distance, 100_000.0)
    }

    /** Three moments of one day: its height over the equator and speed differ, the orbit's tilt does not. */
    @Test
    fun itSwaysWithItsOrbitsTilt() {
        val day = listOf(
            listOf(31904330L, 5750394, -727921) to listOf(-39L, 16, -1188),
            listOf(31895972L, 5756739, -940132) to listOf(-33L, 40, -726),
            listOf(31899706L, 5795117, -710177) to listOf(38L, 20, 1213),
        ).map { (position, velocity) -> SatelliteOrbit.ofStateVectors(position, velocity)!! }
        for (orbit in day) assertEquals(1.85, orbit.inclination, 0.01)
        assertEquals(listOf(71.3, 43.7, 72.8), day.map { Math.round(it.speed * 10) / 10.0 })
        assertEquals(listOf(180.0, 180.0, 0.0), day.map { Math.round(it.course / 45) % 8 * 45.0 })
        // From 51° N it goes away as it sinks south, and comes nearer again.
        val doppler = day.map { it.from(LatLon(51.0, 10.0)).dopplerHz(2198.6) }
        assertEquals(-64.0, doppler[0], 1.5)
        assertEquals(-40.0, doppler[1], 1.5)
        assertEquals(63.0, doppler[2], 1.5)
        // The change of the way over a second is the same.
        val at = day[2]
        val later = at.copy(x = at.x + at.vx, y = at.y + at.vy, z = at.z + at.vz)
        val place = LatLon(51.0, 10.0)
        assertEquals(later.from(place).distance - at.from(place).distance, at.from(place).receding, 0.01)
    }

    /** What one broadcast says, carried on for 79 minutes (by the network's clock), is what the next one said. */
    @Test
    fun itGoesOnAsTheNextBroadcastSays() {
        val then = SatelliteOrbit.ofStateVectors(listOf(31904330, 5750394, -727921), listOf(-39, 16, -1188))!!.after(4_756.3)
        val told = SatelliteOrbit.ofStateVectors(listOf(31895972, 5756739, -940132), listOf(-33, 40, -726))!!
        assertEquals(told.x, then.x, 2_000.0)
        assertEquals(told.y, then.y, 2_000.0)
        assertEquals(told.z, then.z, 2_000.0)
        assertEquals(told.vz, then.vz, 0.2)
        // A day later it is where it was.
        val day = told.after(86_164.1)
        assertEquals(told.latitude, day.latitude, 0.05)
        assertEquals(told.longitude, day.longitude, 0.1)
    }

    @Test
    fun theSatelliteMovesOnBetweenTwoBroadcasts() {
        val tracker = NbiotCellTracker(decoder::decode)
        for (block in listOf(sib1, sib31)) tracker.on(broadcast(block))
        val told = tracker.snapshot().getValue(1).satellite!!
        assertEquals(told, told.asOf(told.at))
        assertEquals(told, told.asOf(told.at - 5_000))
        val later = told.asOf(told.at + 120_000)
        assertEquals(told.orbit!!.z + 120 * told.orbit!!.vz, later.orbit!!.z, 1_000.0)
        assertEquals(told.feederM!! + 120 * told.feederRecedingMs!!, later.feederM!!, 1.0)
        // Both of the same moment, also after the four minutes the phone may use them; and none for ever.
        val quarter = told.asOf(told.at + 900_000)
        assertEquals(told.feederM!! + 900 * told.feederRecedingMs!!, quarter.feederM!!, 1.0)
        assertEquals(told.orbit!!.after(900.0), quarter.orbit)
        val hours = told.asOf(told.at + 7_200_000)
        assertEquals(told.orbit!!.after(7_200.0), hours.orbit)
        assertNull(hours.feederMs ?: hours.feederRecedingMs ?: hours.roundTripMs(38_000_000.0))
        assertNull(told.asOf(told.at + 43_201_000).orbit)
        assertEquals(550, told.asOf(told.at + 90_000_000).offsetMs)
    }

    private fun satellite(sib31: String): ServingSatellite {
        val tracker = NbiotCellTracker(decoder::decode)
        for (block in listOf(sib1, sib31)) tracker.on(broadcast(block))
        return tracker.snapshot().getValue(1).satellite!!
    }

    /** The satellites of the next three are made up. This low one's delay changes by the square of the time. */
    @Test
    fun aLowSatellitesDelayBends() {
        val told = satellite("002146c0800000251e7f680000003514800020000e078155ff97a71010c80000")
        assertEquals("LEO", told.orbit!!.kind)
        assertFalse(told.later)
        assertTrue(satellite("002146c4800000251e7f680000003514800020000c078155ff97896801900000").later)
        assertEquals(0.0, told.feederRecedingMs!!, 0.0)
        val later = told.asOf(told.at + 8_000)
        assertEquals(1_918.7, later.feederM!! - told.feederM!!, 0.1)
        assertEquals(479.7, later.feederRecedingMs!!, 0.1)
        // Told for ten seconds; where it is can be told for a quarter of an hour.
        assertNull(told.asOf(told.at + 11_000).feederM)
        assertNotNull(told.asOf(told.at + 899_000).orbit)
        assertNull(told.asOf(told.at + 901_000).orbit)
    }

    /** The network may count from a point on the way to the ground station: the round trip has the rest too. */
    @Test
    fun theReferencePointMayBeOnTheWay() {
        val told = satellite("00214682f9b369657c2577d28829ffd88004dfb77d7700060023f44c38000000")
        assertEquals(57, told.beyondMs)
        assertEquals(29_979_200.0, told.feederM!!, 100.0)
        assertEquals(256.85 + 200 + 57, told.roundTripMs(38_500_000.0)!!, 0.1)
    }

    /** Or from the satellite itself: no way to show, and the rest is all the way down. */
    @Test
    fun theReferencePointMayBeTheSatellite() {
        val told = satellite("00214682f9b369657c2577d28829ffd88004dfb77c000001ff97f44d00000000")
        assertEquals(0.0, told.feederMs!!, 0.0)
        assertEquals(257, told.beyondMs)
        assertNull(told.feederM)
        assertEquals(256.85 + 257, told.roundTripMs(38_500_000.0)!!, 0.1)
    }

    @Test
    fun aClearedPlaceIsNoOrbit() {
        assertNull(SatelliteOrbit.ofStateVectors(List(3) { -33_554_432L }, List(3) { -131_072L }))
        assertNull(SatelliteOrbit.ofStateVectors(listOf(0, 0, 0), listOf(0, 0, 0)))
        assertNull(SatelliteOrbit.ofStateVectors(listOf(31903141, 5751383), listOf(-40, 19, -1161)))
    }
}
