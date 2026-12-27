package com.efira.app.ui.files

import org.junit.Assert.assertEquals
import org.junit.Test

class MastNamesTest {
    private val four = listOf("eNB 402360", "eNB 402363", "gNB 2215701", "gNB 2215702")

    private fun lines(names: List<String>, room: Int, most: Int = 4) = nameLines(names, most) { it.length <= room }

    @Test
    fun namesShareLinesAndStayWhole() {
        assertEquals(listOf(four.joinToString(" · ")), lines(four, 60))
        assertEquals(listOf("eNB 402360 · eNB 402363", "gNB 2215701 · gNB 2215702"), lines(four, 26))
        assertEquals(four, lines(four, 14))
        assertEquals(listOf("eNB 402360"), lines(four.take(1), 14))
    }

    @Test
    fun theLastLineCountsThoseLeftOut() {
        assertEquals(listOf("eNB 402360 · eNB 402363", "gNB 2215701 · +3"), lines(four + listOf("gNB 2215703", "gNB 2215704"), 26, most = 2))
        assertEquals("room for the count too", listOf("eNB 402360 · +3"), lines(four, 26, most = 1))
        assertEquals(listOf("eNB 402360 · eNB 402363 · +2"), lines(four, 28, most = 1))
    }

    @Test
    fun aNameLongerThanALineStandsAlone() {
        assertEquals(listOf("Main Street 22, water tower", "eNB 1 · eNB 2"), lines(listOf("Main Street 22, water tower", "eNB 1", "eNB 2"), 14))
    }
}
