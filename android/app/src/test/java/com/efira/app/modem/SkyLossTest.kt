package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SkyLossTest {
    private fun SkyLoss.at(second: Int, enabled: Boolean = true): Boolean? = lost(second * 1_000L, enabled)
    private fun SkyLoss.fixes(seconds: IntRange) = seconds.forEach { on(it * 1_000L); fix(it * 1_000L) }
    private fun SkyLoss.searches(seconds: IntRange) = seconds.forEach { on(it * 1_000L) }

    @Test
    fun lostTenSecondsAfterTheLastFix() {
        val loss = SkyLoss(0, 0)
        loss.fixes(1..20)
        loss.searches(21..40)
        assertEquals(false, loss.at(29))
        assertEquals(true, loss.at(30))
        loss.fix(41_000)
        assertEquals(false, loss.at(41))
    }

    @Test
    fun aShortGapIsNoLoss() {
        val loss = SkyLoss(0, 0)
        loss.fixes(1..20)
        loss.searches(21..27)
        for (second in 21..27) assertEquals(false, loss.at(second))
        loss.fixes(28..30)
        assertEquals(false, loss.at(38))
    }

    @Test
    fun aSearchFromTheStartIsLostToo() {
        val loss = SkyLoss(0, 0)
        loss.searches(1..12)
        assertEquals(false, loss.at(9))
        assertEquals(true, loss.at(10))
    }

    @Test
    fun aReceiverStoppedWithAFixRests() {
        val loss = SkyLoss(0, 0)
        loss.fixes(1..20)
        loss.off(21_000)
        assertEquals(false, loss.at(300))
        // Started again, it has its ten seconds from there.
        loss.on(300_000)
        assertEquals(false, loss.at(309))
        assertEquals(true, loss.at(310))
    }

    @Test
    fun aReceiverStoppedWithoutAFixStaysLost() {
        val loss = SkyLoss(0, 0)
        loss.fixes(1..20)
        loss.searches(21..26)
        // Stopped and started within the ten seconds: they go on.
        loss.off(26_500)
        loss.on(27_000)
        assertEquals(true, loss.at(30))
        loss.off(40_000)
        assertEquals(true, loss.at(300))
    }

    @Test
    fun unknownUntilTheReceiverSpeaks() {
        // Watched from 100 s, the last fix at 50 s.
        val searching = SkyLoss(100_000, 50_000)
        assertNull(searching.at(100))
        searching.on(101_000)
        assertEquals(true, searching.at(101))
        val silent = SkyLoss(100_000, 50_000)
        assertNull(silent.at(102))
        assertEquals(false, silent.at(103))
    }

    @Test
    fun locationSwitchedOffIsALoss() {
        val loss = SkyLoss(0, 0)
        loss.fixes(1..20)
        loss.off(20_500)
        assertEquals(false, loss.at(29, enabled = false))
        assertEquals(true, loss.at(30, enabled = false))
        assertEquals(false, loss.at(30, enabled = true))
    }
}
