package com.efira.app.ui.modem

import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequirementChecksTest {
    @Test
    fun `without root Shizuku stands in for it`() {
        for (access in listOf(RootAccess.NO_SU, RootAccess.DENIED)) {
            assertEquals(Mark.SKIP, rootMark(access, ShizukuNow.ALLOWED))
            assertEquals(Mark.PASS, shizukuMark(access, ShizukuNow.ALLOWED, rootServes = false))
            assertFalse(checksFail(access, null, lent = true))
        }
    }

    @Test
    fun `with neither the missing one that can be had fails`() {
        for (shizuku in ShizukuNow.entries - ShizukuNow.ALLOWED) {
            assertEquals(Mark.SKIP, rootMark(RootAccess.NO_SU, shizuku))
            assertEquals(Mark.FAIL, rootMark(RootAccess.DENIED, shizuku))
            assertEquals(Mark.FAIL, shizukuMark(RootAccess.NO_SU, shizuku, rootServes = false))
        }
        assertTrue(checksFail(RootAccess.NO_SU, null))
        assertTrue(checksFail(RootAccess.DENIED, null))
    }

    @Test
    fun `with root Shizuku is asked for only where root does not serve`() {
        assertEquals(Mark.SKIP, shizukuMark(RootAccess.GRANTED, ShizukuNow.NOT_INSTALLED, rootServes = true))
        assertEquals(Mark.FAIL, shizukuMark(RootAccess.GRANTED, ShizukuNow.NOT_INSTALLED, rootServes = false))
        assertEquals(Mark.PASS, shizukuMark(RootAccess.GRANTED, ShizukuNow.ALLOWED, rootServes = true))
    }

    @Test
    fun `nothing fails before root has answered`() {
        for (shizuku in ShizukuNow.entries - ShizukuNow.ALLOWED) {
            assertEquals(Mark.WAIT, rootMark(RootAccess.UNKNOWN, shizuku))
            assertEquals(Mark.WAIT, shizukuMark(RootAccess.UNKNOWN, shizuku, rootServes = false))
        }
        assertFalse(checksFail(RootAccess.UNKNOWN, null))
    }

    @Test
    fun `a modem root does not reach fails whatever Shizuku does`() {
        val none = RootFailure(RootFailure.Reason.NO_HELPER, "no modem")
        assertTrue(checksFail(RootAccess.GRANTED, none, lent = true))
        assertFalse(checksFail(RootAccess.GRANTED, none, heldByRoot = true))
        assertFalse(checksFail(RootAccess.GRANTED, null))
    }

    @Test
    fun `only the menu's own words are put differently`() {
        assertTrue(menuTalk("the menu opened on «Select STACK»"))
        assertTrue(menuTalk("the menu did not answer"))
        assertFalse(menuTalk("Shizuku is not running"))
    }
}
