package com.efira.app.modem.mtk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which SIM the RIL's AT socket answers for, by its `+CIMI`: a change must not reach the other one. */
class MediatekSideTest {
    @Test
    fun aSubscriberNumberNamesItsSim() {
        assertTrue(MediatekSource.answersFor("001010123456789", "00101"))
        assertFalse(MediatekSource.answersFor("001029876543210", "00101"))
        // Three-digit network codes; the number among other text.
        assertTrue(MediatekSource.answersFor("+CIMI: 310030123456789", "310030"))
        assertFalse(MediatekSource.answersFor("310260123456789", "310030"))
    }

    /** No card, a channel without the command, or an Android that keeps the network to itself: nothing to compare. */
    @Test
    fun withoutEitherThereIsNothingToCompare() {
        assertTrue(MediatekSource.answersFor("", "00101"))
        assertTrue(MediatekSource.answersFor("001010123456789", null))
        assertTrue(MediatekSource.answersFor("001010123456789", ""))
    }
}
