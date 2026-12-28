package com.efira.app.remotemodem

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.HelperLink
import com.efira.app.modem.qc.QcLogRaw
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import kotlin.concurrent.thread

class RemoteQualcommSourceTest {

    @Test
    fun deviceListJsonRoundTripAndValidation() {
        val list = listOf(
            RemoteDevice(id = "dev-1", name = "Nighthawk M1", type = RemoteDeviceType.QUALCOMM, host = "192.168.40.1", port = 43555),
            RemoteDevice(id = "dev-2", name = "MTK 5G CPE", type = RemoteDeviceType.MEDIATEK, host = "192.168.91.1", port = 10001),
        )
        val decoded = RemoteDevice.decodeList(RemoteDevice.encodeList(list))
        assertEquals(list, decoded)

        assertTrue(RemoteDevice.validHost("192.168.40.1"))
        assertTrue(RemoteDevice.validHost("hotspot.local"))
        assertFalse(RemoteDevice.validHost(""))
        assertFalse(RemoteDevice.validHost("192.168.40.1/diag"))
        assertFalse(RemoteDevice.validHost("bad host"))

        assertEquals(43555, RemoteDevice.parsePort("43555"))
        assertNull(RemoteDevice.parsePort("0"))
        assertNull(RemoteDevice.parsePort("70000"))
        assertNull(RemoteDevice.parsePort("abc"))

        assertEquals("192.168.91.1" to 10001, RemoteDevice.parseHostPort("192.168.91.1:10001"))
        assertNull(RemoteDevice.parseHostPort("192.168.91.1"))

        val mtkStatus = com.efira.app.remotemtk.RemoteMtkStatus(
            active = true,
            endpoint = "192.168.1.1:10001",
            error = com.efira.app.speedtest.LocalNetwork.BLOCKED,
        )
        val unified = RemoteModemStatus.fromMtk(mtkStatus)
        assertTrue(unified.localNetworkBlocked)
        assertEquals(com.efira.app.speedtest.LocalNetwork.BLOCKED, unified.error)
    }

    @Test
    fun tcpHelperLinkHandshakeRequestAndBytes() {
        val server = ServerSocket(0)
        val payloadBytes = byteArrayOf(0x10, 0x01, 0x22, 0x33, 0x44, 0x55)
        val worker = thread {
            server.use { srv ->
                srv.accept().use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                    val out = client.getOutputStream()
                    while (true) {
                        val line = reader.readLine() ?: break
                        val req = JSONObject(line)
                        when (req.optString("cmd")) {
                            "version" -> out.write("""{"ok":true,"version":"efira-147","qmi":true}""".toByteArray() + '\n'.code.toByte())
                            "stats" -> out.write("""{"ok":true,"version":"efira-147","logs":42,"carriers":[]}""".toByteArray() + '\n'.code.toByte())
                            "diag" -> {
                                out.write("""{"ok":true,"level":1,"bytes":${payloadBytes.size},"last":1,"more":false}""".toByteArray() + '\n'.code.toByte())
                                out.write(payloadBytes)
                            }
                        }
                        out.flush()
                    }
                }
            }
        }

        val link = TcpHelperLink("127.0.0.1", server.localPort)
        try {
            link.ensure()
            assertEquals("efira-147", link.remoteVersion)
            assertTrue(link.remoteHasQmi)
            assertTrue(link.isConnected)

            val stats = link.request(JSONObject().put("cmd", "stats").put("sim", 1))
            assertEquals(42L, stats.optLong("logs"))

            val (hdr, bytes) = link.requestBytes(JSONObject().put("cmd", "diag").put("since", 0))
            assertTrue(hdr.optBoolean("ok"))
            assertEquals(payloadBytes.toList(), bytes.toList())
            assertTrue(link.bytesReceived > payloadBytes.size)
        } finally {
            link.stop()
            worker.join(2_000)
        }
    }

    @Test
    fun pollRoundDecodesStatsB0c2IdentityAndSignalling() {
        // Real Nighthawk M1 stats shape (Band 3 PCell + 1 SCell)
        val statsJson = """
            {
              "ok": true,
              "version": "efira-147",
              "logs": 534,
              "sim": 1,
              "sim_tags": false,
              "dsds_logs": 0,
              "route": "md",
              "md_dev": "/dev/diag",
              "md": "on: processor 0 over /dev/diag",
              "md_logs": [534, 0, 0, 0, 0],
              "carriers": [
                {
                  "slot": 0, "earfcn": 1576, "pci": 499, "state": 2,
                  "rsrp": -78.24, "rsrq": -11.42, "sinr": 15.69,
                  "cqi0": 12.0, "tb": 2, "mbps": 0.002
                },
                {
                  "slot": 1, "earfcn": 500, "pci": 303, "state": 2,
                  "rsrp": -93.94, "rsrq": -12.31, "tb": 0
                }
              ],
              "nr": []
            }
        """.trimIndent()

        // 0xB0C2 version 3 payload:
        // [u8 ver=3][u16 pci=499][u32 earfcn=1576][u32 ul_earfcn=19576][u8 dl_rb=100 (20MHz)][u8 ul_rb=100]
        // [u32 cellId=0x01234501][u16 tac=4123][u32 band=3][u16 mcc=724][u8 mncDigits=2][u16 mnc=10]
        val b0c2 = ByteArray(28)
        b0c2[0] = 3
        putLe(b0c2, 1, 499L, 2)
        putLe(b0c2, 3, 1576L, 4)
        putLe(b0c2, 7, 19576L, 4)
        b0c2[11] = 100
        b0c2[12] = 100
        putLe(b0c2, 13, 0x01234501L, 4)
        putLe(b0c2, 17, 4123L, 2)
        putLe(b0c2, 19, 3L, 4)
        putLe(b0c2, 23, 724L, 2)
        b0c2[25] = 2
        putLe(b0c2, 26, 10L, 2)
        val b0c2Hex = b0c2.joinToString("") { "%02x".format(it) }

        val fakeLink = object : HelperLink {
            override fun ensure() {}
            override fun close() {}
            override fun stop() {}
            override fun requestBytes(body: JSONObject): Pair<JSONObject, ByteArray> =
                JSONObject().put("ok", true).put("bytes", 0) to ByteArray(0)

            override fun request(body: JSONObject): JSONObject = when (body.optString("cmd")) {
                "stats" -> JSONObject(statsJson)
                "l3" -> JSONObject()
                    .put("ok", true)
                    .put(
                        "msgs",
                        JSONArray().put(
                            JSONObject()
                                .put("n", 1)
                                .put("t", 1_700_000_000_000L)
                                .put("sim", 1)
                                .put("code", 0xB0C0)
                                .put("hex", "0f0d2100f3012806000029c005000000000700400b8cf4a5e070"),
                        ),
                    )
                    .put("last", 1)
                "combos" -> JSONObject().put("ok", true).put("msgs", JSONArray()).put("last", 0).put("more", false)
                "raw" -> JSONObject()
                    .put("ok", true)
                    .put("code", "B0C2")
                    .put("seen", 1)
                    .put("logs", JSONArray().put(JSONObject().put("t", 1_700_000_000_000L).put("sim", 1).put("len", b0c2.size).put("hex", b0c2Hex)))
                else -> JSONObject().put("ok", true)
            }
        }

        val receivedLogs = ArrayList<QcLogRaw>()
        val source = RemoteQualcommSource(wallMs = { 1_700_000_001_000L })
        source.onLogs = { receivedLogs += it }

        val reading = source.pollRound(fakeLink, "192.168.40.1:43555")
        assertEquals(SourceKind.QUALCOMM, reading.snapshot.source)
        assertEquals(1, reading.snapshot.sims.size)

        val sim = reading.snapshot.sims.first()
        assertEquals(NetworkMode.LTE_CA, sim.mode)
        assertEquals(2, sim.cells.size)

        val pcell = sim.cells.first { it.role == CellRole.PRIMARY }
        assertEquals(Rat.LTE, pcell.rat)
        assertEquals(1576, pcell.arfcn)
        assertEquals(499, pcell.pci)
        assertEquals("724", pcell.mcc)
        assertEquals("10", pcell.mnc)
        assertEquals(4123, pcell.tac)
        assertEquals(0x01234501L, pcell.cellId)
        assertEquals(20_000, pcell.bandwidthKhz)
        assertNotNull(pcell.rsrp)
        assertEquals(-78.24, pcell.rsrp!!, 0.01)

        val scell = sim.cells.first { it.role == CellRole.SECONDARY }
        assertEquals(500, scell.arfcn)
        assertEquals(303, scell.pci)

        assertEquals(1, receivedLogs.size)
        assertEquals(0xB0C0, receivedLogs.first().code)
        assertTrue(source.status.value.connected)
        assertEquals(534L, source.status.value.count)
    }

    private fun putLe(buf: ByteArray, offset: Int, value: Long, bytes: Int) {
        for (i in 0 until bytes) {
            buf[offset + i] = ((value shr (8 * i)) and 0xFFL).toByte()
        }
    }
}
