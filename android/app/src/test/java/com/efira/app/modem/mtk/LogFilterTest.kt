package com.efira.app.modem.mtk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The logger's filter in the helper's words. */
class LogFilterTest {
    @Test
    fun everyWordOfTheHelperIsKnown() {
        for (state in LogFilter.State.entries) assertEquals(state, LogFilter.of(state.key, "").state)
        // An older helper says nothing.
        assertEquals(LogFilter.State.MAKING, LogFilter.of("", "").state)
    }

    @Test
    fun nvramGoesOnlyAWayTheHelperNames() {
        for (way in LogFilter.Nvram.entries) assertEquals(way, LogFilter.Nvram.of(way.key))
        // An older helper names none, a newer one maybe another.
        assertEquals(LogFilter.Nvram.NONE, LogFilter.Nvram.of(""))
        assertEquals(LogFilter.Nvram.NONE, LogFilter.Nvram.of("another"))
    }

    @Test
    fun theStepsAreShownOnlyWhereTheFileCanBeChosen() {
        assertTrue(LogFilter.of("phone", "").choosable)
        assertEquals("4_UltraSlim", LogFilter.of("other", "4_UltraSlim").other)
        assertTrue(LogFilter.of("other", "4_UltraSlim").choosable)
        for (word in listOf("making", "selecting", "setting", "full", "silent", "unable", "once", "asking")) assertFalse(LogFilter.of(word, "").choosable)
        for (state in LogFilter.State.entries) assertEquals(state.name, state.key in listOf("phone", "other", "once", "asking"), LogFilter.of(state.key, "").offered)
        assertEquals("", LogFilter.of("full", "x").other)
    }
}
