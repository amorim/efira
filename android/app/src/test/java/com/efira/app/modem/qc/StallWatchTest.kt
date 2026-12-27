package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import com.efira.app.modem.sampleOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A DIAG stream that stops under a transfer is told from a quiet modem, and its window from one with nothing sent. */
class StallWatchTest {
    private val watch = StallWatch()

    @Test
    fun silenceUnderATransferIsAStall() {
        assertFalse(watch.round(10_000, 3, 230_000, onCell = true))
        // The window the logs stopped in still has some.
        assertFalse(watch.round(11_000, 800, 230_000, onCell = true))
        assertTrue(watch.round(12_000, 1_800, 128_000, onCell = true))
        assertEquals(1_800, watch.lasted(12_000))
        // It outlasts the transfer, and ends with the next log.
        assertTrue(watch.round(13_000, 2_800, 0, onCell = true))
        assertTrue(watch.round(14_000, 3_800, null, onCell = true))
        assertFalse(watch.round(15_000, 20, 0, onCell = true))
        assertEquals(0, watch.lasted(15_000))
    }

    @Test
    fun aQuietModemIsNotStalled() {
        // Idle: a log every paging cycle at most, and a trickle of background data.
        for (second in 1..60) assertFalse(watch.round(second * 1_000L, 2_400, 40, onCell = true))
        // Without counters, without the helper's silence, and off LTE and NR nothing is concluded.
        assertFalse(watch.round(70_000, 5_000, null, onCell = true))
        assertFalse(watch.round(71_000, null, 50_000, onCell = true))
        assertFalse(watch.round(72_000, 5_000, 50_000, onCell = false))
    }

    private val quiet = """{"ok":true,"ms":1002,"quiet":1799,"carriers":[{"slot":0,"earfcn":1602,"pci":43,"state":2,"band":3,"bw":20.0,"rsrp":-65.0,"tb":0,"mbps":0.000,"mbps_sched":0.000}],"nr":[]}"""

    private fun sim(line: JSONObject) = SimRadio(
        subscriptionId = 2, slot = 1, carrier = "Test", mode = NetworkMode.LTE,
        cells = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 43, arfcn = 1602, band = 3)), diag = DiagStats.parse(line),
    )

    @Test
    fun aStalledWindowHasNoRate() {
        val idle = DiagStats.parse(JSONObject(quiet))
        assertEquals(0.0, idle.downMbps!!, 0.0)
        val stalled = DiagStats.parse(JSONObject(quiet).put("stalled", 1))
        assertTrue(stalled.stalled)
        assertNull(stalled.downMbps)
        assertNull(stalled.upMbps)
        assertNull(stalled.lteDownMbps)
        assertNull(stalled.downMbpsOf(stalled.carriers.first()))
        // A gap on the chart, not a line at 0.
        assertNull(sampleOf(1_000, sim(JSONObject(quiet).put("stalled", 1)))!!.down)
        assertEquals(0.0, sampleOf(1_000, sim(JSONObject(quiet)))!!.down!!, 0.0)
    }
}
