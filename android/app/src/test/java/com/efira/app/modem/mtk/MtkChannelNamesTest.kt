package com.efira.app.modem.mtk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The channels of a log read without the modem's layout: MOLY.NR17.R2 numbers 5G's broadcast one higher. */
class MtkChannelNamesTest {
    private fun stored(id: Int, software: String) = MtkSignal.channel(id, MtkSignal.namesOf(id, software))

    private val older = listOf("MOLY.NR15.R3.MP.V4.6.P18", "MOLY.NR16.R1.MP3.TC8.PR1.SP.V1.P97", "MOLY.NR17.R1.MP5.TC8.PR1.SP.V1.P33", "")
    private val newer = "MOLY.NR17.R2.MP2.TC8.PR1.SP.V3.P20"

    @Test
    fun broadcastSinceTheSecondReleaseOfTheNewest() {
        assertEquals(1317, stored(1318, newer))
        assertEquals(1318, stored(1319, newer))
        for (software in older) {
            assertEquals(software, 1317, stored(1317, software))
            assertEquals(software, 1318, stored(1318, software))
        }
    }

    @Test
    fun partsOfTheCapabilityExchange() {
        // Freq Band List, the three filters: stored under the app's own numbers.
        val own = listOf(1316, 1390, 1317, 1318, 1391, 1392)
        assertEquals(own, (1316..1321).map { stored(it, newer) })
        for (software in older) assertEquals(software, own, (1315..1320).map { stored(it, software) })
        for (software in older + newer) for (id in listOf(708, 709, 1307, 1308)) assertEquals(id, stored(id, software))
    }

    @Test
    fun theRestAsInTheTable() {
        for (software in older + newer) {
            for (id in listOf(703, 1301, 1314, 801)) assertEquals(id, stored(id, software))
            // A segment of an uplink message, SCG failure's results: not decoded.
            for (id in listOf(710, 1309, 1322)) assertNull(stored(id, software))
        }
        assertNull(stored(1315, newer))
        assertNull(stored(1321, older.first()))
    }
}
