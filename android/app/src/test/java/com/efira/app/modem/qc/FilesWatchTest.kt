package com.efira.app.modem.qc

import com.efira.app.modem.CellLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesWatchTest {
    private var now = 1_000L
    private val files = FilesWatch { now }

    @Test
    fun aModemThatNeverAnsweredIsLeftAloneForAWhile() {
        assertFalse(files.away)
        repeat(FilesWatch.FIRST_TRIES) {
            assertFalse(files.away)
            files.unanswered()
        }
        assertTrue(files.away)
        now += FilesWatch.AWAY_MS - 1
        assertTrue(files.away)
        now += 1
        assertFalse(files.away)
        // Asked once more, silent again.
        files.unanswered()
        assertTrue(files.away)
        files.answered()
        assertFalse(files.away)
    }

    @Test
    fun aModemThatAnsweredMayLoseARequest() {
        files.answered()
        repeat(FilesWatch.TRIES - 1) { files.unanswered() }
        assertFalse(files.away)
        files.unanswered()
        assertTrue(files.away)
        files.reset()
        assertFalse(files.away)
    }

    @Test
    fun lteLocksAreKeptAsText() {
        val cells = listOf(CellLock(500, 384), CellLock(500, 385))
        assertEquals(cells, LteLockMemory.parse(LteLockMemory.text(cells)))
        assertEquals(emptyList<CellLock>(), LteLockMemory.parse(LteLockMemory.text(emptyList())))
        assertEquals(listOf(CellLock(38948, 1)), LteLockMemory.parse("x/1,5,38948/1"))
    }

    @Test
    fun aRefusalIsNamedOnce() {
        assertEquals("QMI error 71", com.efira.app.ui.modem.withoutRefusal("the modem refused (QMI error 71)"))
        assertEquals("QMI error 48 with the radio off too", com.efira.app.ui.modem.withoutRefusal("the modem refused (QMI error 48) with the radio off too"))
        assertEquals("the modem refused the restart", com.efira.app.ui.modem.withoutRefusal("the modem refused the restart"))
        assertEquals("LTE bands: the modem refused (QMI error 3)", com.efira.app.ui.modem.withoutRefusal("LTE bands: the modem refused (QMI error 3)"))
    }
}
