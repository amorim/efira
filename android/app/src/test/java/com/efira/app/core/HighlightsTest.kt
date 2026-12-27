package com.efira.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HighlightsTest {
    @Test
    fun storedFormRoundTrips() {
        val set = Highlights(
            bands = listOf(Highlight("B20", 0), Highlight("n78", 6, 0xAA66CC)),
            carriers = listOf(Highlight("L1300", 4), Highlight("N636666", 1, 0x00FF00)),
        )
        assertEquals("B20@0,n78@6:AA66CC|L1300@4,N636666@1:00FF00", set.key)
        assertEquals(set, Highlights.parse(set.key))
        assertEquals(Highlights(), Highlights.parse(""))
        assertNull(Highlights.parse(null))
    }

    @Test
    fun brokenEntriesAndWrongListsAreDropped() {
        // A carrier among the bands, a band among the carriers, junk and a repeat.
        val read = Highlights.parse("B20@0,L1300@2,zz,B20@3|n78@1,N100@5")!!
        assertEquals(listOf(Highlight("B20", 0)), read.bands)
        assertEquals(listOf(Highlight("N100", 5)), read.carriers)
    }

    @Test
    fun keysSayWhatTheyAre() {
        assertFalse(Highlight("B20", 0).carrier)
        assertFalse(Highlight("B20", 0).nr)
        assertTrue(Highlight("n78", 0).nr)
        assertTrue(Highlight("L1300", 0).carrier)
        assertTrue(Highlight("N636666", 0).carrier && Highlight("N636666", 0).nr)
        assertEquals(636666L, Highlight("N636666", 0).number)
    }

    @Test
    fun typedBandsAndChannels() {
        assertEquals("B20", Highlights.typedBand("20"))
        assertEquals("B20", Highlights.typedBand(" b20 "))
        assertEquals("n78", Highlights.typedBand("N78"))
        assertNull(Highlights.typedBand("x"))
        assertNull(Highlights.typedBand("B0"))
        assertEquals("L1300", Highlights.typedChannel("1300", nr = false))
        assertEquals("N636666", Highlights.typedChannel("636666", nr = true))
        assertNull(Highlights.typedChannel("636666", nr = false))
        assertNull(Highlights.typedChannel("-1", nr = true))
    }

    @Test
    fun bandsAsFilesNameThem() {
        for (text in listOf("B20", "20", " b20 ", "LTE 20", "LTE20")) assertEquals(text, listOf("B20"), Highlights.namedBands(text, nr = false))
        for (text in listOf("n78", "78", "N78", "NR78")) assertEquals(text, listOf("n78"), Highlights.namedBands(text, nr = true))
        assertEquals(listOf("n77", "n78"), Highlights.namedBands("n77/78", nr = true))
        // Frequencies and other words are no bands.
        for (text in listOf(null, "", "800", "L1800", "1800", "0", "B", "mid", "B3/")) assertEquals(text, emptyList<String>(), Highlights.namedBands(text, nr = false))
        assertEquals(emptyList<String>(), Highlights.namedBands("700", nr = true))
    }

    @Test
    fun addingReplacingRemovingAndNextHue() {
        var set = Highlights().with(Highlight("B20", 0)).with(Highlight("L1300", 1)).with(Highlight("n78", 2))
        assertEquals(listOf("B20", "n78"), set.bands.map { it.key })
        assertEquals(3, set.nextHue())
        set = set.with(Highlight("B20", 0, 0x123456))
        assertEquals(0x123456, set.bands.first().own)
        set = set.without("B20")
        assertEquals(listOf("n78"), set.bands.map { it.key })
        assertEquals(0, set.nextHue())
        // Orange and yellow come last; all eight taken, they repeat in turn.
        assertEquals(1, Highlights((listOf(0, 3, 5, 6, 7, 4)).map { Highlight("B${it + 1}", it) }).nextHue())
        val full = Highlights((0 until Highlights.HUES).map { Highlight("B${it + 1}", it) })
        assertEquals(0, full.nextHue())
    }
}
