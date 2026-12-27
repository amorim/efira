package com.efira.app.modem.sec

import com.efira.app.modem.sec.DmSilence.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A silent diagnostic port against a phone without service. */
class DmSilenceTest {
    private val silence = DmSilence()

    /** Rounds a second apart from [from] s to [to] s of silence; the last one's step. */
    private fun silent(from: Int, to: Int, onAir: Boolean = true, asks: (Int) -> Int = { 1 }, answers: (Int) -> Int = { 1 }): Step =
        (from..to).map { s -> silence.round(s * 1_000L, s * 1_000L, asks(s), answers(s)) { onAir } }.last()

    @Test
    fun aModemThatSendsIsRead() {
        for (s in 0..60) assertEquals(Step.READ, silence.round(s * 1_000L, 200, 1, 1) { error("not asked while it sends") })
    }

    @Test
    fun silenceOnTheAirWaitsThenGivesUp() {
        assertEquals(Step.READ, silent(0, 2))
        assertEquals(Step.WAIT, silent(3, 17))
        assertEquals(Step.LOST, silent(18, 18))
    }

    @Test
    fun withoutServiceSilenceIsReadAsItIs() {
        assertEquals(Step.READ, silent(0, 300, onAir = false))
        // Service comes back: the modem has its time to begin anew.
        assertEquals(Step.WAIT, silent(301, 315))
        assertEquals(Step.LOST, silent(316, 316))
    }

    @Test
    fun anItemEndsTheSilence() {
        silent(0, 17)
        assertEquals(Step.READ, silence.round(18_000, 100, 2, 2) { true })
        assertEquals(Step.WAIT, silence.round(22_000, 3_100, 2, 2) { true })
    }

    @Test
    fun saysWhetherTheModemAnswersAtAll() {
        silent(0, 7)
        assertNull(silence.answered)
        silent(8, 18, asks = { 2 }, answers = { 2 })
        assertEquals(true, silence.answered)
        silence.reset()
        silent(0, 7)
        silent(8, 18, asks = { 2 }, answers = { 1 })
        assertEquals(false, silence.answered)
    }
}
