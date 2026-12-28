package com.efira.app.modem.moto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the recorder keeps up, counted from the reader's answers. */
class MotoPaceTest {
    private var now = 1_000L
    private val pace = MotoPace { now }
    private var logs = 0L

    /** [times] answers, each [ms] after the last with something new in it. */
    private fun comes(times: Int, ms: Long) = repeat(times) {
        now += ms
        logs += 10
        pace.saw(logs, 1_000_000.0)
    }

    @Test
    fun aLogThatComesEachSecondIsSaidSo() {
        assertEquals("nothing measured\n", pace.report())
        comes(200, 1_000)
        assertEquals("read for 199 s, 1.0 MB/s; the log stood still up to 1.5 s 100 %, up to 3.0 s 0 %, up to 5.0 s 0 %, up to 10.0 s 0 %, up to 30.0 s 0 %, longer 0 %\n", pace.report())
    }

    @Test
    fun aStopOfTheRecorderIsNoPauseOfTheLog() {
        comes(70, 1_000)
        pace.pause()
        now += 60_000
        comes(2, 1_000)
        assertTrue(pace.report().contains("up to 1.5 s 100 %"))
        // A reader that begins again counts from the start.
        logs = 0
        now += 60_000
        comes(2, 1_000)
        assertFalse(pace.report().contains("longer 1"))
    }

    @Test
    fun answersWithNothingNewLengthenThePause() {
        comes(2, 1_000)
        repeat(4) { now += 1_000; pace.saw(logs, 0.0) }
        comes(1, 1_000)
        assertTrue(pace.report().contains("up to 5.0 s 83 %"))
    }

    @Test
    fun theBatteryIsCountedOffTheChargerOnly() {
        comes(2, 1_000)
        pace.battery(MotoPace.Battery(80, 4_000_000, -400_000))
        now += 600_000
        pace.battery(MotoPace.Battery(78, 3_950_000, -200_000))
        now += 600_000
        pace.battery(null)
        now += 600_000
        pace.battery(MotoPace.Battery(60, 3_000_000, -300_000))
        assertTrue(pace.report(), pace.report().contains("on battery 10 min: level -2 %, charge counter -50000 (3000000 now), current -300000 on average of 3;"))
    }

    @Test
    fun aPhoneThatCountsNothingIsSaidSo() {
        comes(2, 1_000)
        pace.battery(MotoPace.Battery(80, null, null))
        now += 120_000
        pace.battery(MotoPace.Battery(80, null, null))
        assertTrue(pace.report(), pace.report().contains("on battery 2 min: level +0 %, charge counter +0 (unknown now), current unknown on average of 0;"))
    }
}
