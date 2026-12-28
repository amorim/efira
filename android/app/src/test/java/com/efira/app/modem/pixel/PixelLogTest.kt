package com.efira.app.modem.pixel

import com.efira.app.modem.sec.SdmRaw
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class PixelLogTest {
    @get:Rule
    val folder = TemporaryFolder()

    // ── The archive ──

    private fun entry(name: String, data: ByteArray): ByteArray {
        val head = ByteArray(512)
        name.toByteArray().copyInto(head)
        "%011o".format(data.size).toByteArray().copyInto(head, 124)
        head[156] = '0'.code.toByte()
        return head + data + ByteArray((512 - data.size % 512) % 512)
    }

    private fun <T> tar(bytes: ByteArray, use: (RandomAccessFile) -> T): T =
        RandomAccessFile(folder.newFile().apply { writeBytes(bytes) }, "r").use(use)

    @Test
    fun `only the timed log files, oldest first`() {
        val newer = ByteArray(700) { 1 }
        val older = ByteArray(512) { 2 }
        val made = entry("sbuff_20260101055827.sdm", newer) + entry("sbuff_20260101055808.sdm", older) + entry("sbuff_power_on_log.sdm", newer) +
            entry("sbuff_profile.sdm", older) + entry("nv_normal.bin", ByteArray(9)) + ByteArray(1024)
        tar(made) { file ->
            val logs = SbuffArchive.logs(file)!!
            assertEquals(listOf("sbuff_20260101055808.sdm", "sbuff_20260101055827.sdm"), logs.map { it.name })
            assertEquals(700, logs[1].size)
            file.seek(logs[1].offset)
            assertArrayEquals(newer, ByteArray(700).also(file::readFully))
        }
    }

    @Test
    fun `an archive still being written is not read`() {
        val whole = entry("sbuff_20260101055827.sdm", ByteArray(2_000)) + ByteArray(1024)
        for (cut in listOf(0, 100, 512, 1_500, 2_560)) assertNull("at $cut", tar(whole.copyOf(cut)) { SbuffArchive.logs(it) })
        assertEquals(1, tar(whole) { SbuffArchive.logs(it) }?.size)
    }

    @Test
    fun `the logger's part is timed, its marks cut between two reads`() {
        var now = 1_000L
        val sections = PixelLogHelper.Sections { now }
        sections.take("text\n------ Section start: dump_mod")
        assertNull(sections.loggerMs)
        now = 1_100
        sections.take("emlog ------\nmore\n------ Section e")
        now = 8_200
        sections.take("nd: dump_modemlog ------\n")
        assertEquals(7_100L, sections.loggerMs)
    }

    // ── The messages ──

    @Test
    fun `messages get the time of their tick`() {
        val at = 1_798_433_900_000L
        val tick = 100L
        // Ten seconds and one second before the clock's reading, across the wrap of the count.
        val lines = sequenceOf(
            """S 1 {"items":[]}""",
            """L {"msgs":[{"n":1,"t":$at,"k":${tick - 32_768 + 4_294_967_296},"r":1,"g":2,"c":82,"hex":"0102"},{"n":2,"t":$at,"k":${tick - 327_680 + 4_294_967_296},"r":2,"g":2,"c":87,"hex":"03"}],"clock":{"t":$at,"k":$tick}}""",
        )
        var number = 40L
        val found = SbuffMessages.of(lines) { ++number }
        assertEquals(listOf(SdmRaw.CLOCK, SdmRaw.signalCode(2, 87), SdmRaw.signalCode(2, 82)), found.map { it.code })
        assertEquals(listOf(at, at - 10_000, at - 1_000), found.map { it.at })
        assertEquals(listOf(2, 1), found.drop(1).map { it.sim })
        assertEquals(listOf(41L, 42L), found.drop(1).map { it.number })
    }

    @Test
    fun `without the modem's clock there is no telling when`() {
        assertTrue(SbuffMessages.of(sequenceOf("""L {"msgs":[{"n":1,"t":5,"k":7,"r":1,"g":2,"c":82,"hex":"01"}]}""")) { 1 }.isEmpty())
    }

    // ── The events ──

    @Test
    fun `events out of the log's lines, at the modem's moments`() {
        val lines = listOf(
            "Sending RPC request to trigger TEA flush events",
            "[MINT] [Domain: LTE_RRC_METRICS] [Token: d8823f1e] [Timestamp: 1798463129304]: RRC Connection Setup Success (stack_id: 1, serv_plmn: 26201), wait for RRC Reconfig before transitioning to RRC Connected.",
            "[MINT] [Domain: LTE_DM] [Token: b4155ea3] [Timestamp: 1798463126554]: |CC0 Mx0 Sc0| PCell SINR Avg: 10.06 RX Count: 2]",
            "[MINT] [Domain: LTE_RRC_METRICS] [Token: 9becf25f] [Timestamp: 1798463130001]: RRC Reestablishment Request (stack_id: 0, serv_plmn: 26202, reest_reason: 4, rsrp: -101)[4=RACH_FAIL, 5=RLC_MAX_RETRANS, 6=T310_EXP, 7=T312_EXP, others=NOT_RLF].",
            "[TEA] [Domain: LTE_RRC_METRICS] [Token: 010e1dae] [Timestamp: 1798463130002]: LTE Handover End (stack_id: 0, serv_plmn: 26202, is_success: 0.)",
        )
        val events = lines.mapNotNull(PixelEvents::parse)
        assertEquals(listOf(1_798_463_129_304, 1_798_463_126_554, 1_798_463_130_001, 1_798_463_130_002), events.map { it.at })
        assertEquals(PixelEvents.SETUP, events[0].token)
        val told = events.mapNotNull(PixelEvents::told)
        assertEquals(listOf(1, 0, 0), told.map { it.slot })
        assertEquals(listOf("ERRC_Connection_Setup_OK", "LTE_Radio_Link_Failure", "LTE_Handover_Failure"), told.map { it.title })
        assertEquals(listOf(null, "RACH problem · -101 dBm", null), told.map { it.detail })
    }

    @Test
    fun `an event the app has no name for, and one without its arguments`() {
        fun event(token: Int, text: String) = PixelEvents.Event(1, token, text)
        assertNull(PixelEvents.told(event(0x12345678, "x (stack_id: 0)")))
        assertNull(PixelEvents.told(event(PixelEvents.SETUP, "RRC Connection Setup Success")))
        assertNull(PixelEvents.told(event(PixelEvents.HANDOVER, "LTE Handover End (stack_id: 0, serv_plmn: 26202)")))
        assertNull(PixelEvents.told(event(PixelEvents.SETUP, "RRC Connection Setup Success (stack_id: 3, serv_plmn: 26201)")))
        assertNull(PixelEvents.told(event(PixelEvents.REESTABLISHMENT, "RRC Reestablishment Request (stack_id: 0, serv_plmn: 0, reest_reason: 9, rsrp: 0)"))!!.detail)
    }
}
