package com.efira.app.modem.sec

import com.efira.app.modem.qc.NbiotReads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** What a Pixel 9's satellite service logs of the cell it is on (901-98, band 256). */
class NtnMetricsLogTest {
    private fun line(at: String, rsrp: Int, sinr: Int, earfcn: Int = 229_362) =
        "  $at  4122  4122 I SconeSatelliteMetricsConverter: Modem-NTN-Metrics: {\"attach_rej_cnt\":0,\"band\":256,\"current_modem_state\":3,\"dc_i_level\":4294967289," +
            "\"earfcn\":$earfcn,\"frequency_offset\":-2,\"rach_cnt\":0,\"rsrp\":$rsrp,\"rsrq\":-15,\"rssi\":-115,\"rx_antenna_id\":2,\"sinr\":$sinr,\"tx_pwr\":0} [CONTEXT x=\"y\" ]"

    @Test
    fun theNewestLineOfThisStay() {
        val log = line("1798192292.072", -130, -3) + "\n" + line("1798192302.077", -139, -15) + "\n"
        val told = NtnMetricsLog.latest(log, 1_798_192_290_000)!!
        assertEquals(1_798_192_302_077, told.at)
        assertEquals(listOf<Int?>(229_362, -139, -15, -115, -15), told.run { listOf(earfcn, rsrp, rsrq, rssi, sinr) })
        assertEquals(-2, told.frequencyOffset)
        assertNull(told.reads)
        val counted = line("1798192302.077", -139, -15).replace("\"rach_cnt\":0", "\"mib_crc_failure_cnt\":132,\"mib_read_success_cnt\":4,\"mib_read_timeout_cnt\":1,\"rach_cnt\":0,\"sib1_crc_failure_cnt\":13,\"sib1_read_success_cnt\":4")
        assertEquals(NbiotReads(4, 132, 4, 13), NtnMetricsLog.latest(counted, 0)!!.reads)
        // Only an earlier stay's, no channel, no level, nothing.
        assertNull(NtnMetricsLog.latest(log, 1_798_192_400_000))
        assertNull(NtnMetricsLog.latest(line("1798192302.077", -139, -15, earfcn = 0), 0))
        assertNull(NtnMetricsLog.latest(line("1798192302.077", 0, 0), 0)!!.rsrp)
        assertNull(NtnMetricsLog.latest("", 0))
    }

    @Test
    fun readWhileOnTheCellAndForgottenAfter() {
        var log = line("1798192200.000", -120, 5)
        var reads = 0
        val metrics = NtnMetricsLog({ reads++; log }, { it() })
        val start = 1_798_192_290_000L
        assertNull(metrics.item(null, start - 1_000))
        assertEquals(0, reads)
        // The last stay's line is not this one's.
        assertNull(metrics.item(start, start))
        log = line("1798192292.072", -130, -3)
        assertNull(metrics.item(start, start + 1_000))
        val item = metrics.item(start, start + 5_000)!!
        assertEquals(2_928, item.ageMs)
        assertEquals(229_362, SdmDecode.Bytes(item.bytes).u32(0))
        assertEquals(2, reads)
        assertNotNull(metrics.item(start, start + 6_000))
        assertNull(metrics.item(null, start + 7_000))
        // Straight on another cell: not the last one's channel.
        assertNull(metrics.item(start + 6_500, start + 8_000))
    }

    /** After an hour on a cell; the zeros at an item's end stay too. */
    @Test
    fun largeCountsStayWhole() {
        fun bytes(broken: Int) = SdmDecode.Bytes(NtnMetricsLog.item(NtnMetricsLog.Metrics(0, 229_362, -139, -23, -116, -15, -48_000, NbiotReads(4, broken, 4, 0)), 0).bytes)
        assertEquals(33, bytes(0).size)
        assertEquals(listOf(-48_000, 4, 132_001, 4, 0), bytes(132_001).run { listOf(12, 16, 20, 24, 28).map(::u32) })
    }

    /** What was told before the clock went back two minutes is not of now. */
    @Test
    fun aClockSetBackForgetsTheLast() {
        var log = line("1798192490.000", -130, -3)
        val metrics = NtnMetricsLog({ log }, { it() })
        val start = 1_798_192_290_000L
        assertNotNull(metrics.item(start, start + 201_000))
        log = ""
        assertNull(metrics.item(start, start + 81_000))
        assertNull(metrics.item(start, start + 141_000))
        // Nor when the clock is there again.
        assertNull(metrics.item(start, start + 201_000))
    }

    @Test
    fun aSilentServiceIsAskedSeldom() {
        var reads = 0
        val metrics = NtnMetricsLog({ reads++; "" }, { it() })
        for (second in 0 until 180) metrics.item(0, second * 1_000L)
        assertEquals(36, reads)
        for (second in 180 until 780) metrics.item(0, second * 1_000L)
        assertEquals(46, reads)
        // The next stay's first question doesn't wait for it, nor does one after the clock was set back.
        metrics.item(null, 781_000)
        metrics.item(782_000, 782_000)
        assertEquals(47, reads)
        metrics.item(782_000, 82_000)
        assertEquals(48, reads)
    }

    @Test
    fun anAnswerAfterTheCellWasLeftIsNotTheNextOnes() {
        val waiting = ArrayDeque<() -> Unit>()
        val metrics = NtnMetricsLog({ line("1798192292.072", -130, -3) }, { waiting += it })
        val start = 1_798_192_290_000L
        assertNull(metrics.item(start, start + 3_000))
        assertNull(metrics.item(null, start + 4_000))
        waiting.removeFirst()()
        assertNull(metrics.item(start + 4_500, start + 5_000))
    }
}
