package com.efira.app.ui.modem

import com.efira.app.ui.settings.CoveredIds
import com.efira.app.ui.settings.HiddenIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HoldCopyTest {
    @Test
    fun `a value goes as written`() {
        assertEquals("26888449", clipText("26888449"))
        assertEquals("105005 / 1", clipText("105005 / 1"))
    }

    @Test
    fun `the marks of a covered identity stay out`() {
        assertEquals("26888449", clipText(CoveredIds.mark("26888449")))
        assertEquals("232 01 H:C0A80101", clipText("232 01 " + CoveredIds.mark("H:C0A80101")))
    }

    @Test
    fun `the break points of a long address stay out`() {
        assertEquals("2a00:1:2::9", clipText("2a00:\u200B1:\u200B2:\u200B:\u200B9"))
    }

    @Test
    fun `nothing to copy without a value or with a hidden one`() {
        assertNull(clipText(null))
        assertNull(clipText(""))
        assertNull(clipText(HiddenIds.DASH))
        assertNull(clipText(CoveredIds.mark(HiddenIds.DASH)))
    }
}
