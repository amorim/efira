package com.efira.app.modem

import com.efira.app.modem.asn1.NasLte
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** LTE default bearers and their APN-AMBR (TS 24.301 §9.9.4.2, §9.9.4.29). Bearers are made up. */
class LteSessionsTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun esm(body: String) = L3Message(1, 0, 1, L3Layer.LTE_ESM, false, null, "ESM", null, null, null, hex(body))

    /** Bearer 5, QCI 8, APN "internet", IPv4 10.0.0.1, then [options]. */
    private fun activate(options: String) = esm("52 01 c1  01 08  09 08696e7465726e6574  05 01 0a000001  $options")

    @Test
    fun onlyTheExtendedAmbrIsSent() {
        // 16777 × 256 Mbit/s each way (about 2³² kbit/s), no APN-AMBR beside it.
        val tracker = SessionTracker()
        tracker.on(activate("5f 06 06 4189 06 4189"))
        val bearer = tracker.of(0)!!.bearers.single()
        assertEquals("internet", bearer.apn)
        assertEquals("4.295 Tbps", bearer.ambrDown)
        assertEquals("4.295 Tbps", bearer.ambrUp)
    }

    @Test
    fun theExtendedAmbrCountsOnlyAbove65280Mbps() {
        // APN-AMBR 4096 / 256 Mbit/s; the extended IE's 4000 Mbit/s each way is not above 65280 Mbit/s, so ignored.
        val tracker = SessionTracker()
        tracker.on(activate("5e 06 fe fe fa fa 0f 00  5f 06 03 03e8 03 03e8"))
        val bearer = tracker.of(0)!!.bearers.single()
        assertEquals("4096 Mbps", bearer.ambrDown)
        assertEquals("256 Mbps", bearer.ambrUp)
        // A modification raises the downlink above the APN-AMBR's range: 300 × 256 Mbit/s.
        tracker.on(esm("52 00 c9  5f 06 06 012c 03 03e8"))
        val modified = tracker.of(0)!!.bearers.single()
        assertEquals("76800 Mbps", modified.ambrDown)
        assertEquals("256 Mbps", modified.ambrUp)
    }

    @Test
    fun aBearerSetUpBeforeListeningComesFromItsModification() {
        val tracker = SessionTracker()
        tracker.on(activate(""))
        // Bearer 6, never seen set up: QCI 8 and its connection's APN-AMBR, 4096 / 256 Mbit/s.
        tracker.on(esm("62 00 c9  5b 01 08  5e 06 fe fe fa fa 0f 00"))
        val bearers = tracker.of(0)!!.bearers
        assertEquals(listOf(5, 6), bearers.map { it.identity })
        val modified = bearers[1]
        assertNull(modified.default)
        assertEquals("8", modified.qci)
        assertNull(modified.apn)
        assertNull(modified.ipv4)
        assertEquals("4096 Mbps", modified.ambrDown)
        assertEquals("256 Mbps", modified.ambrUp)
        // A later modification updates it in place, keeping what it does not repeat.
        tracker.on(esm("62 00 c9  5b 01 09"))
        val again = tracker.of(0)!!.bearers[1]
        assertEquals("9", again.qci)
        assertEquals("4096 Mbps", again.ambrDown)
        // A modification of an unknown bearer that gives nothing kept adds no bearer.
        assertFalse(tracker.on(esm("72 00 c9")))
        assertEquals(2, tracker.of(0)!!.bearers.size)
    }

    @Test
    fun ratesTakeTheirUnit() {
        assertEquals("384 Kbps", NasLte.rate(384))
        assertEquals("1.024 Mbps", NasLte.rate(1_024))
        assertEquals("50 Mbps", NasLte.rate(50_000))
        assertEquals("1 Mbps", NasLte.rate(999.9996))
        assertEquals("65280 Mbps", NasLte.rate(65_280_000))
        assertEquals("999999.999 Mbps", NasLte.rate(999_999_999))
        assertEquals("1 Tbps", NasLte.rate(999_999_999.6))
        assertEquals("4.295 Tbps", NasLte.rate(4_294_967_295))
        assertEquals("256000 Tbps", NasLte.rate(256e12))
    }

    private fun links(vararg links: DataLink) = com.efira.app.modem.qc.ShellLinks(1, 1, 1, links.toList())

    /** Each card as "identity class name", "–" for a dash. */
    private fun shown(tracker: SessionTracker) = tracker.of(0)!!.eutraCards().map { "${it.identity ?: "–"} ${it.qosClass ?: "–"} ${it.name ?: "–"}" }

    @Test
    fun androidsConnectionsStandInForBearersSetUpBeforeListening() {
        val internet = DataLink(1, "CONNECTED", "internet", "Internet", listOf("default"), "LTE", "ccmni0", ipv4 = "10.0.0.9", qci = "6")
        val ims = DataLink(2, "CONNECTED", "IMS", "IMS", listOf("ims"), "LTE", "ccmni1", ipv6 = "2001:db8::1:2:3:4", qci = "5")
        val tracker = SessionTracker()
        tracker.on(links(ims, internet, DataLink(3, "DISCONNECTED", "mms", null, listOf("mms"), failCause = "MISSING_UNKNOWN_APN")))
        assertEquals(listOf("– 5 IMS", "– 6 internet"), shown(tracker))
        assertEquals("1:2:3:4", tracker.of(0)!!.eutraCards()[0].ipv6)
        // NAS names one of them, by its APN: it stays in its place, with the network's values.
        tracker.on(activate("5e 06 fe fe fa fa 0f 00"))
        assertEquals(listOf("– 5 IMS", "5 8 internet"), shown(tracker))
        assertEquals(listOf(false, true), tracker.of(0)!!.eutraCards().map { it.agreed })
        assertEquals("4096 Mbps", tracker.of(0)!!.eutraCards()[1].ambrDown)
        // The network's APN with its operator identifier: "ims.mnc001.mcc262.gprs". All named: the network's order.
        tracker.on(esm("62 01 c1  01 05  17 03696d73 066d6e63303031 066d6363323632 0467707273  05 01 0a000002"))
        assertEquals(listOf("5 8 internet", "6 5 ims.mnc001.mcc262.gprs"), shown(tracker))
    }

    @Test
    fun aConnectionWithoutItsApnIsToldByItsUse() {
        val ims = DataLink(-1, "CONNECTED", null, null, listOf("ims"), "LTE", "ccmni1", ipv6 = "2001:db8::2")
        val tracker = SessionTracker()
        tracker.on(links(ims, DataLink(-1, "CONNECTED", null, null, listOf("default"), "LTE", "ccmni0", ipv4 = "10.0.0.9")))
        // The internet bearer has another address, but is the only one of its kind: Android's list is a step behind.
        tracker.on(activate(""))
        assertEquals(listOf("– – –", "5 8 internet"), shown(tracker))
        // A dedicated bearer says nothing of the connections.
        val call = SessionTracker()
        call.on(links(ims))
        call.on(esm("72 00 c5  06  01 01  00"))
        assertEquals(listOf("– – –", "7 1 –"), shown(call))
    }

    @Test
    fun aConnectionOverWifiIsNoBearer() {
        val tracker = SessionTracker()
        tracker.on(links(DataLink(1, "CONNECTED", "ims", "IMS", listOf("ims"), "IWLAN", "ipsec1")))
        assertEquals(emptyList<String>(), shown(tracker))
    }
}
