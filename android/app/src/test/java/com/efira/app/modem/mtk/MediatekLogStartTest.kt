package com.efira.app.modem.mtk

import com.efira.app.modem.mtk.MediatekSource.Companion.LogStart
import com.efira.app.modem.mtk.MediatekSource.Companion.logStart
import org.junit.Assert.assertEquals
import org.junit.Test

/** When a Pixel's modem log counts as missing: only once the helper's startup is over. */
class MediatekLogStartTest {
    private fun status(mode: String, started: Boolean) =
        MediatekStatus(mode, at = "/dev/socket/rild-atci", error = "", bytes = 0, rate = 0, ageMs = -1, logger = emptyList(), started = started, step = "opening libmipc.so")

    @Test
    fun aStartupStillGoingIsNoMissingLog() {
        assertEquals(LogStart.OPENING, logStart(status("none", started = false)))
        assertEquals(LogStart.OPENING, logStart(null))
    }

    @Test
    fun anOpenLogIsReadBeforeTheAgentAnswers() {
        assertEquals(LogStart.OPEN, logStart(status("wwan", started = false)))
        assertEquals(LogStart.OPEN, logStart(status("wwan", started = true)))
    }

    @Test
    fun aStartupOverWithoutALogIsAMissingOne() {
        assertEquals(LogStart.NONE, logStart(status("none", started = true)))
    }
}
