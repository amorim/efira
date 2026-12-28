package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingPaceTest {
    private var now = 1_000L
    private val pace = ReadingPace { now }
    private fun cells(held: Boolean = false) = Reading.Cells(RadioSnapshot(SourceKind.QUALCOMM, now, emptyList()), held = held)
    private fun every(ms: Long, times: Int, held: Int = 0) = repeat(times) {
        now += ms
        pace.saw(cells())
        repeat(held) { pace.saw(cells(held = true)) }
    }

    @Test
    fun theStepIsOfNewFiguresAlone() {
        every(600, 7, held = 2)
        assertNull("six gaps are not enough", pace.stepMs.value)
        every(640, 1, held = 2)
        assertEquals(600L, pace.stepMs.value)
        // Traffic: the logger writes more often.
        every(170, 15)
        assertEquals(200L, pace.stepMs.value)
    }

    @Test
    fun aPauseOrAStopBeginsAnew() {
        every(1_000, 10)
        assertEquals(1_000L, pace.stepMs.value)
        every(20_000, 1)
        assertNull(pace.stepMs.value)
        every(1_000, 7)
        assertEquals(1_000L, pace.stepMs.value)
        pace.saw(Reading.Stopped(Blocked.NO_SIM))
        assertNull(pace.stepMs.value)
    }

    @Test
    fun aLittleMoreThanAskedIsAsAsked() {
        assertFalse(ReadingPace.lags(null, 250))
        assertFalse(ReadingPace.lags(300, 250))
        assertTrue(ReadingPace.lags(400, 250))
        assertFalse(ReadingPace.lags(600, 500))
        assertTrue(ReadingPace.lags(2_000, 1_000))
        assertFalse(ReadingPace.lags(1_100, 1_000))
    }
}
