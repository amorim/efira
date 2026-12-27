package com.efira.app.modem.shizuku

import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.QcLogRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ModemPaceTest {
    private var now = 100_000L
    private var reads = true
    private val pace = ModemPace({ reads }, { now })
    private val lines = ArrayList<String>()
    private val messages = ArrayList<Long>()

    private fun sip(at: Long) = L3.sipLog(at, at, 2, true, "ACK sip:x SIP/2.0\r\n\r\n".toByteArray())
    private fun modem(vararg at: Long) = at.map { QcLogRaw(it, it, 2, 0xB821, ByteArray(4)) }
    private fun reach(at: Long) = pace.reach(at, { lines += it }, { logs -> messages += logs.map { it.at } })

    @Test
    fun theSipStandsAmongTheModemsMessagesByItsTime() {
        for (at in listOf(99_100L, 99_300, 99_310, 99_900)) assertTrue(pace.keeps(sip(at)))
        assertEquals(listOf(99_100L, 99_200, 99_300, 99_310, 99_400), pace.among(modem(99_200, 99_400)).map { it.at })
        // The last waits for the modem's log to be as far.
        assertEquals(99_500, reach(99_500))
        assertEquals(emptyList<Long>(), messages)
        now = 101_000
        reach(99_950)
        assertEquals(listOf(99_900L), messages)
        val alone = modem(99_960)
        assertSame(alone, pace.among(alone))
    }

    @Test
    fun theLinesWaitForTheFiguresOfTheirSecond() {
        pace.keeps("a", 99_200)
        pace.keeps("b", 99_800)
        assertEquals(99_500, reach(99_500))
        assertEquals(listOf("a"), lines)
        // The same figures again, and older ones: the moment does not go back.
        assertEquals(99_500, reach(99_100))
        assertEquals(99_800, reach(99_800))
        assertEquals(listOf("a", "b"), lines)
    }

    @Test
    fun aModemWithNothingToLogHoldsNothingBackForLong() {
        pace.keeps("a", 99_900)
        pace.keeps(sip(99_950))
        reach(95_000)
        assertEquals(0, lines.size + messages.size)
        now = 99_950 + ModemPace.MOST_MS
        assertEquals(99_950, reach(95_000))
        assertEquals(listOf("a"), lines)
        assertEquals(listOf(99_950L), messages)
    }

    @Test
    fun nothingWaitsWithoutTheModemsLog() {
        pace.keeps("a", 99_900)
        pace.keeps(sip(99_950))
        reads = false
        assertFalse(pace.keeps("b", 99_960))
        assertFalse(pace.keeps(sip(99_960)))
        // What waited goes at the next reading, whatever it is of.
        assertEquals(now, reach(0))
        assertEquals(listOf("a"), lines)
        assertEquals(listOf(99_950L), messages)
    }

    @Test
    fun aClockSetBackLosesNothing() {
        reach(100_000)
        pace.keeps("a", 99_990)
        now = 40_000
        pace.keeps("b", 39_990)
        assertEquals(39_500, reach(39_500))
        assertEquals(listOf("a"), lines)
        assertEquals(39_995, reach(39_995))
        assertEquals(listOf("a", "b"), lines)
    }

    @Test
    fun theMessagesOfAnEndedReadingAreKeptInTheLog() {
        pace.keeps("a", 99_900)
        pace.keeps(sip(99_950))
        pace.leave { logs -> messages += logs.map { it.at } }
        assertEquals(listOf(99_950L), messages)
        now += 10_000
        reach(now)
        assertEquals(0, lines.size)
    }
}
