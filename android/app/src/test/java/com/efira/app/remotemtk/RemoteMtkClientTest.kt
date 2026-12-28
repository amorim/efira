package com.efira.app.remotemtk

import com.efira.app.modem.Reading
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class RemoteMtkClientTest {

    private fun wrapDataFrame(payload: ByteArray, kind: Int = 0x10): ByteArray {
        val frame = ByteArray(16 + payload.size)
        MtkFrameParser.wr32le(frame, 0, MtkFrameParser.FRAME_MAGIC)
        MtkFrameParser.wr32le(frame, 4, payload.size)
        MtkFrameParser.wr32le(frame, 8, kind)
        MtkFrameParser.wr32le(frame, 12, payload.size xor kind xor MtkFrameParser.FRAME_MAGIC)
        System.arraycopy(payload, 0, frame, 16, payload.size)
        return frame
    }

    private fun buildRecord(type: Int, body: ByteArray): ByteArray {
        val len = 4 + body.size
        val rec = ByteArray(len)
        rec[0] = (type and 0xFF).toByte()
        rec[1] = (len and 0xFF).toByte()
        rec[2] = ((len ushr 8) and 0xFF).toByte()
        rec[3] = ((len ushr 16) and 0xFF).toByte()
        System.arraycopy(body, 0, rec, 4, body.size)
        return rec
    }

    @Test
    fun parsesEndpointVariants() {
        assertEquals("192.168.91.1" to 10001, RemoteMtkClient.parseEndpoint("192.168.91.1:10001"))
        assertEquals("192.168.91.1" to 10001, RemoteMtkClient.parseEndpoint(" 192.168.91.1 "))
        assertEquals("10.0.0.1" to 12345, RemoteMtkClient.parseEndpoint("10.0.0.1:12345"))
        assertNull(RemoteMtkClient.parseEndpoint(""))
        assertNull(RemoteMtkClient.parseEndpoint("192.168.91.1:99999"))
        assertNull(RemoteMtkClient.parseEndpoint("192.168.91.1:abc"))
    }

    @Test
    fun buildsValidAgentRequestFrame() {
        val frame = MtkFrameParser.buildRequestFrame(type = 5, seq = 7, payload = byteArrayOf(1, 4, 0))
        assertEquals(39, frame.size)
        assertEquals(MtkFrameParser.FRAME_MAGIC, MtkFrameParser.rd32le(frame, 0))
        val payLen = MtkFrameParser.rd32le(frame, 4)
        val kind = MtkFrameParser.rd32le(frame, 8)
        val check = MtkFrameParser.rd32le(frame, 12)
        assertEquals(23, payLen)
        assertEquals(0xA010, kind)
        assertEquals(payLen xor kind xor MtkFrameParser.FRAME_MAGIC, check)
        // Record 0x17 marker
        assertEquals(0x0817, MtkFrameParser.rd32le(frame, 16))
        assertEquals(0xE5CFDBAC.toInt(), MtkFrameParser.rd32le(frame, 20))
        // Record 0x12 request
        val w0 = MtkFrameParser.rd32le(frame, 24)
        val w1 = MtkFrameParser.rd32le(frame, 28)
        assertEquals(w0 + w1, MtkFrameParser.rd32le(frame, 32))
        assertEquals(0x12, frame[24].toInt() and 0xFF)
        assertEquals(7, frame[29].toInt() and 0xFF)
        assertEquals(5, frame[30].toInt() and 0xFF)
    }

    @Test
    fun parsesIcdAndHandshakeReplyAcrossChunkBoundaries() {
        var nowMono = 1_000L
        var nowWall = 1_700_000_000_000L
        val parser = MtkFrameParser(monoMs = { nowMono }, wallMs = { nowWall })

        // Arm handshake reply for request type 1 -> expects answer type 2
        parser.armWait(seq = 0, expect = MtkFrameParser.expectedAnswerType(1))
        val replyBody = ByteArray(16)
        replyBody[1] = 0 // seq
        replyBody[2] = 2 // answer type
        val replyRec = buildRecord(0x12, replyBody)

        // ICD record 0x9002 (NR serving)
        val icdBody = ByteArray(24)
        icdBody[0] = 0x10 // protocol stack 1
        icdBody[2] = 0x02
        icdBody[3] = 0x90.toByte()
        val icdRec = buildRecord(0x11, icdBody)

        val stream = byteArrayOf(0xDE.toByte(), 0xAD.toByte()) + wrapDataFrame(replyRec + icdRec)
        // Feed 7 bytes at a time to exercise stream chunking & resync
        var off = 0
        while (off < stream.size) {
            val n = minOf(7, stream.size - off)
            parser.feed(stream.copyOfRange(off, off + n), n)
            off += n
        }

        val waitRes = parser.takeWaitResult()
        assertNotNull(waitRes)
        assertEquals(0x12, waitRes!![0].toInt() and 0xFF)
        assertEquals(2, waitRes[6].toInt() and 0xFF)

        nowMono = 1_250L
        val pulled = parser.pullRecords(setOf(0x9002), emptySet())
        assertEquals(1, pulled.size)
        assertEquals(0x9002, pulled[0].code)
        assertEquals(0x11, pulled[0].type)
        assertEquals(250L, pulled[0].ageMs)
    }

    @Test
    fun extractsOtaFrom0x15TraceAndSkipsTextTrace() {
        val parser = MtkFrameParser(monoMs = { 500L }, wallMs = { 123_456L }, rawDiagLevel = { 1 })

        // Non-OTA text trace (kind != 0x0F) should be skipped without adding to OTA or raw diag
        val textTrace = ByteArray(32)
        textTrace[1] = 1 // indexed trace
        textTrace[8] = 0x01 // kind != 0x0F
        val textRec = buildRecord(0x15, textTrace)

        // OTA trace (kind = 0x0F) with PEER marker 8F 9A 9A 8D, channel 1301 (NR RRC DL-DCCH), 4-byte PDU
        val pdu = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        val otaBody = ByteArray(4 + 8 + 4 + 12 + pdu.size)
        otaBody[1] = 1 // p[5] == 1
        // b = p + 8 => starts at otaBody[4]
        MtkFrameParser.wr32le(otaBody, 4, 0x1234) // trace id
        otaBody[8] = 0x0F // b[4] == 0x0F (OTA)
        otaBody[10] = 0x42; otaBody[11] = 0x01 // module = 0x0142
        // 4 bytes of "before" parameters at otaBody[12..15]
        otaBody[12] = 0x11; otaBody[13] = 0x22; otaBody[14] = 0x33; otaBody[15] = 0x44
        // PEER marker at otaBody[16..19]
        otaBody[16] = 0x8F.toByte(); otaBody[17] = 0x9A.toByte(); otaBody[18] = 0x9A.toByte(); otaBody[19] = 0x8D.toByte()
        // channel = 1301 at otaBody[22..25]
        MtkFrameParser.wr32le(otaBody, 22, 1301)
        // pdu length = 4 at otaBody[26..27]
        otaBody[26] = pdu.size.toByte()
        System.arraycopy(pdu, 0, otaBody, 28, pdu.size)
        val otaRec = buildRecord(0x15, otaBody)

        val frame = wrapDataFrame(textRec + otaRec)
        parser.feed(frame, frame.size)

        val (last, otas) = parser.pullOta(0)
        assertEquals(1L, last)
        assertEquals(1, otas.size)
        assertEquals(1301, otas[0].channel)
        assertEquals(0x0142, otas[0].module)
        assertEquals(0x1234L, otas[0].id)
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44), otas[0].before)
        assertArrayEquals(pdu, otas[0].pdu)

        // Raw diag level 1 should have captured ONLY the OTA record (14-byte header + otaRec.size)
        val raw = parser.drainRawDiag()
        assertNotNull(raw)
        assertEquals(14 + otaRec.size, raw!!.size)
        assertEquals(0x70, raw[0].toInt() and 0xFF)
    }

    @Test
    fun indexesEm0x13ByEmInfoAndStreamsSip() {
        val parser = MtkFrameParser(monoMs = { 2_000L }, wallMs = { 999_000L })

        // EM 251 (MSG_ID_EM_RAC_INFO_IND)
        val em251Body = ByteArray(64)
        MtkFrameParser.wr32le(em251Body, 16, 1234) // msgId at record offset 20
        MtkFrameParser.wr32le(em251Body, 52, 251)  // em_info at record offset 56
        val em251Rec = buildRecord(0x13, em251Body)

        // EM 107 (SIP)
        val sipBody = ByteArray(64)
        MtkFrameParser.wr32le(sipBody, 16, 1235)
        MtkFrameParser.wr32le(sipBody, 52, 107)
        val sipRec = buildRecord(0x13, sipBody)

        val frame = wrapDataFrame(em251Rec + sipRec)
        parser.feed(frame, frame.size)

        val records = parser.pullRecords(emptySet(), setOf(251))
        assertEquals(1, records.size)
        assertEquals(0x13, records[0].type)
        assertEquals(1234, records[0].code)

        val (last, recent) = parser.pullRecent(0, emptySet(), setOf(107))
        assertTrue(last >= 1L)
        assertEquals(1, recent.size)
        assertEquals(0x13, recent[0].data[0].toInt() and 0xFF)
    }

    @Test
    fun liveRouterEndToEndIfConfigured() {
        val endpoint = (System.getenv("EFIRA_LIVE_MTK_ENDPOINT") ?: System.getProperty("efira.liveMtkEndpoint"))?.trim().orEmpty()
        assumeTrue("Set EFIRA_LIVE_MTK_ENDPOINT=host:port to run live test", endpoint.isNotEmpty())
        val source = RemoteMediatekSource()
        var otaCount = 0
        source.onLogs = { logs -> otaCount += logs.size }
        var decodedCells = 0
        runBlocking {
            source.readings(endpoint, intervalMs = { 1_000L }).take(6).collect { reading ->
                if (reading is Reading.Cells) {
                    val sim = reading.snapshot.sims.firstOrNull()
                    val cells = sim?.cells.orEmpty()
                    if (cells.isNotEmpty()) decodedCells = cells.size
                    val primary = sim?.primary
                    println(
                        "LIVE TICK: connected=${source.status.value.connected} hw=${source.status.value.hardware} " +
                            "sw=${source.status.value.software} mode=${sim?.mode} cells=${cells.size} " +
                            "primary=${primary?.rat} band=${primary?.band} arfcn=${primary?.arfcn} pci=${primary?.pci} " +
                            "rsrp=${primary?.rsrp} rsrq=${primary?.rsrq} sinr=${primary?.sinr} " +
                            "plmn=${primary?.mcc}/${primary?.mnc} tac=${primary?.tac} cid=${primary?.cellId} logs=$otaCount",
                    )
                }
            }
        }
        assertTrue("Expected live TCP connection to $endpoint", source.status.value.frames > 0 || decodedCells > 0)
        assertTrue("Expected at least one decoded cell from live NX620v", decodedCells > 0)
    }
}
