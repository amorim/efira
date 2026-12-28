package com.efira.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class CellDetailsTest {
    private val day = LocalDate.of(2026, 12, 25)
    private val key = CellKey(262_002, CellTech.LTE, 13_321L * 256 + 2)

    private fun prevailing(vararg told: Int) = told.drop(1).fold(Prevailing(told[0], 1)) { all, each -> all.with(each) }

    @Test
    fun theFigureToldTheMostPrevails() {
        assertEquals(2, prevailing(4, 2, 2, 2, 4, 2, 2).value)
        assertTrue(prevailing(4, 2, 2, 2, 4, 2, 2).sure)
        assertFalse("two readings are no proof", prevailing(2, 2).sure)
        assertFalse("nor are as many of either", prevailing(2, 2, 2, 4, 4, 4).sure)
        // A change on the air is taken in time, however long it was otherwise.
        val long = (1..5_000).fold(Prevailing(2, 1)) { all, _ -> all.with(2) }
        assertEquals(4, (1..130).fold(long) { all, _ -> all.with(4) }.value)
    }

    @Test
    fun aLaterDayHasTheLastWord() {
        val first = CellDetails(key, last = day).told(Prevailing(20_000, 10), null, day)
        assertEquals(20_000 to -1, first.widthKhz to first.portCount)
        val older = first.told(Prevailing(10_000, 100), Prevailing(4, 10), day.minusDays(3))
        assertEquals("an older log fills in what is missing alone", 20_000 to 4, older.widthKhz to older.portCount)
        assertEquals(day, older.last)
        val later = older.told(Prevailing(10_000, 100), null, day.plusDays(1))
        assertEquals(10_000 to 4, later.widthKhz to later.portCount)
        assertEquals(day.plusDays(1), later.last)
        val full = CellDetails(key, Prevailing(20_000, 120), last = day)
        assertSame("nothing new", full, full.told(Prevailing(20_000, 60), null, day))
    }

    @Test
    fun theyAreWrittenAndReadBack() {
        val all = listOf(
            CellDetails(key, Prevailing(1_400, 7), null, -1, day),
            CellDetails(CellKey(262_002, CellTech.NR, (46_499L shl 14) or 213), Prevailing(100_000, 120), Prevailing(32, 9), 240, day.minusDays(1)),
        )
        val text = StringBuilder().also { CellDetails.write(it, all) }.toString()
        val back = CellDetails.read((text + "262002;LTE;12\n\n").lineSequence())
        assertEquals(all.map { it.key }, back.keys.toList())
        assertEquals("an estimate kept to the degree", 130, CellDetails.read(sequenceOf("262002;LTE;12;;;;;127;2026-12-25")).values.single().azimuth)
        for (each in all) back.getValue(each.key).let { assertEquals(listOf(each.width, each.ports, each.azimuth, each.last), listOf(it.width, it.ports, it.azimuth, it.last)) }
    }

    @Test
    fun widthsAreInMegahertz() {
        assertEquals(listOf("1.4", "20", "100"), listOf(1_400, 20_000, 100_000).map(CellDetails::megahertz))
        assertEquals("a modem's filler is none", listOf(null, null, 20_000), listOf(0, Int.MAX_VALUE, 20_000).map(CellDetails::widthOf))
        assertEquals(listOf(null, null, 4), listOf(0, 255, 4).map(CellDetails::portsOf))
    }
}
