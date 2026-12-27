package com.efira.app.modem

import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachLog
import com.efira.app.modem.qc.RachMsg1
import com.efira.app.modem.qc.RachMsg2
import com.efira.app.modem.qc.RachMsg3
import com.efira.app.modem.qc.RachMsg4
import com.efira.app.modem.qc.RachTrigger
import com.efira.app.modem.qc.RadioTick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RachTrackerTest {
    private var number = 0L

    private fun trigger(sim: Int = 1, reason: Int = 0) = RachTrigger(++number, 1_000 + number, sim, reason, true, 118, null)
    private fun msg1(frame: Int, sub: Int, power: Int, actual: Int = power, sim: Int = 1) =
        RachMsg1(++number, 1_000 + number, sim, 11, 40, 119, power, actual, RadioTick(frame, sub), RadioTick(frame, sub + 3), RadioTick(frame + 1, sub + 3), sub + 1)
    private fun msg2(frame: Int, sub: Int, sim: Int = 1) = RachMsg2(++number, 1_000 + number, sim, RadioTick(frame, sub), 7, 0x4321)
    private fun msg3(frame: Int, sub: Int, sim: Int = 1) = RachMsg3(++number, 1_000 + number, sim, RadioTick(frame, sub), 90, 3, 0, 1)
    private fun msg4(frame: Int, sub: Int, sim: Int = 1) = RachMsg4(++number, 1_000 + number, sim, RadioTick(frame, sub), true)
    private fun end(counter: Int, result: Int, sim: Int = 1) = RachAttemptEnd(++number, 1_000 + number, sim, counter, result, true, 11, -104, 0, 0x4321, 7, null, 7, 20850)

    private fun RachTracker.feed(vararg logs: RachLog) = logs.forEach(::on)

    @Test
    fun anAccessThatSucceedsAtOnce() {
        val tracker = RachTracker()
        tracker.feed(trigger(), msg1(55, 1, 15), msg2(55, 5), msg3(56, 1), msg4(56, 5), end(1, 0))
        val access = tracker.of(0).single()
        assertEquals(RachReason.CONNECTION_REQUEST, access.reason)
        assertEquals("Idle Camped", access.reason!!.rrcState)
        assertEquals(RachResult.SUCCESS, access.result)
        assertEquals(1, access.tries)
        assertEquals(118, access.pathLoss)
        val attempt = access.attempts.single()
        assertEquals(11, attempt.preamble)
        assertEquals(15, attempt.txPower)
        // Access delay: from the preamble to the response.
        assertEquals(4, attempt.accessDelayMs)
        assertEquals(14, access.totalMs)
        assertEquals(7, attempt.timingAdvance)
        assertEquals(3, attempt.rbCount)
        assertEquals(7, attempt.grantBytes)
        // The other SIM has none.
        assertEquals(emptyList<RachAccess>(), tracker.of(1))
    }

    @Test
    fun aTryWithoutAnAnswerIsFollowedByAnotherInTheSameAccess() {
        val tracker = RachTracker()
        tracker.feed(trigger(reason = 2), msg1(100, 1, 15), end(1, 1))
        assertEquals(RachResult.NO_RESPONSE, tracker.of(0).single().result)
        tracker.feed(msg1(102, 6, 17, 16), msg2(103, 0), msg3(103, 6), msg4(104, 0), end(2, 0))
        val access = tracker.of(0).single()
        assertEquals(RachReason.UL_DATA, access.reason)
        assertEquals("Connected", access.reason!!.rrcState)
        assertEquals(2, access.attempts.size)
        assertEquals(2, access.tries)
        assertEquals(RachResult.SUCCESS, access.result)
        // Requested power of the first try, actual power of the last.
        assertEquals(15, access.attempts.first().txPower)
        assertEquals(16, access.last!!.actualTxPower)
        assertEquals(RachResult.NO_RESPONSE, access.attempts.first().result)
        // From the first preamble: 100.1 to 104.0.
        assertEquals(39, access.totalMs)
    }

    @Test
    fun aPreambleAfterAnAccessIsOverOpensAnotherOne() {
        val tracker = RachTracker()
        tracker.feed(trigger(), msg1(55, 1, 15), msg2(55, 5), msg3(56, 1), msg4(56, 5), end(1, 0))
        // No trigger seen: the reason is unknown.
        tracker.feed(msg1(300, 1, 12), msg2(300, 5))
        val accesses = tracker.of(0)
        assertEquals(2, accesses.size)
        assertNull(accesses.last().reason)
        assertNull(accesses.last().result)
        assertEquals(4, accesses.last().last!!.accessDelayMs)
        assertEquals(RachResult.SUCCESS, accesses.first().result)
    }

    @Test
    fun theSimsAreKeptApartAndOnlyTheLastAccessesStay() {
        val tracker = RachTracker()
        repeat(40) { tracker.feed(trigger(sim = 2), msg1(it, 1, 10, sim = 2), end(1, 0, sim = 2)) }
        tracker.feed(trigger(sim = 1))
        assertEquals(30, tracker.of(1).size)
        assertEquals(1, tracker.of(0).size)
        assertEquals(RadioTick(39, 1), tracker.of(1).last().last!!.sent)
    }

    /** A handover's order of logs: the end comes before the response and Msg3, and the response names no RNTI. */
    @Test
    fun aHandoversLateMessagesBelongToTheAccessThatIsOver() {
        val tracker = RachTracker()
        val over = RachAttemptEnd(++number, 1_000 + number, 1, 1, 0, false, 63, -104, 0, 0, 7, null, null, 1602)
        tracker.feed(trigger(reason = 4), msg1(93, 0, 15), over)
        tracker.feed(RachMsg2(++number, 1_000 + number, 1, RadioTick(93, 5), 1, 0), msg3(94, 1))
        val access = tracker.of(0).single()
        assertEquals(RachReason.HANDOVER, access.reason)
        assertEquals(RachResult.SUCCESS, access.result)
        val attempt = access.attempts.single()
        assertEquals(1, attempt.timingAdvance)
        assertNull(attempt.temporaryRnti)
        assertEquals(5, attempt.accessDelayMs)
        assertEquals(3, attempt.rbCount)
        // On the clock of the cell left: the response counts, its time does not.
        tracker.feed(trigger(reason = 4), msg1(414, 1, 15), RachAttemptEnd(++number, 1_000 + number, 1, 1, 0, false, 63, -104, 0, 0x2C22, 22, null, null, 1602))
        tracker.feed(RachMsg2(++number, 1_000 + number, 1, RadioTick(356, 6), 22, 0))
        assertEquals(2, tracker.of(0).size)
        assertEquals(0x2C22, tracker.of(0).last().last!!.temporaryRnti)
        assertNull(tracker.of(0).last().last!!.accessDelayMs)
        // Later on it is another access's.
        tracker.feed(RachMsg2(++number, 3_000 + number, 1, RadioTick(500, 5), 1, 0x4321))
        assertEquals(3, tracker.of(0).size)
        assertEquals(0x4321, tracker.of(0).last().last!!.temporaryRnti)
    }

    @Test
    fun msg4ToldAfterTheEndBelongsToThatAccess() {
        val tracker = RachTracker()
        tracker.feed(trigger(), msg1(55, 1, 15), msg2(55, 5), msg3(56, 1), end(1, 0), msg4(56, 5))
        val access = tracker.of(0).single()
        assertEquals(RachResult.SUCCESS, access.result)
        assertEquals(true, access.last!!.contentionPassed)
        assertEquals(14, access.totalMs)
    }
}
