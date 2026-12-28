package com.efira.app.modem

import com.efira.app.modem.qc.ShellLinks
import com.efira.app.modem.qc.ShellLogs
import com.efira.app.modem.shizuku.DataCallQos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 5G SA sessions from NAS and Android's connections in one list. Addresses and names are made up. */
class SessionCardsTest {
    private val internet = DataLink(1, "CONNECTED", null, null, listOf("default", "supl"), "NR", "ccmni3", ipv4 = "10.0.0.7", ipv6 = "2001:db8:0:1:c9d3:cc9b:efb8:2049")
    private val ims = DataLink(2, "CONNECTED", null, null, listOf("ims", "mmtel"), "NR", "ccmni2", ipv6 = "2001:db8:0:2:200e:6ddf:7963:d652")

    private fun pdu(identity: Int, fiveQi: Int? = null, dnn: String? = null, ipv4: String? = null, ipv6: String? = null, ambr: String? = null, sst: Int? = null) =
        PduSession(identity, fiveQi, dnn, ipv4, ipv6, ambr, ambr, sst, null)

    private fun cards(agreed: List<PduSession>, vararg links: DataLink) = SimSessions(null, emptyList(), pduSessions = agreed, links = links.toList()).saCards()

    private fun List<SessionCard>.lines() = map { "${it.identity ?: "–"} ${it.qosClass ?: "–"} ${it.name ?: "–"} ${it.ambrDown ?: "–"}" }

    @Test
    fun oneSessionFromNasLeavesTheOthersInPlace() {
        val named = pdu(4, 5, "ims", ipv6 = "200e:6ddf:7963:d652", ambr = "384 Kbps", sst = 1)
        assertEquals(listOf("– – – –", "– – – –"), cards(emptyList(), internet, ims).lines())
        val one = cards(listOf(named), internet, ims)
        assertEquals(listOf("– – – –", "4 5 ims 384 Kbps"), one.lines())
        assertEquals("10.0.0.7", one[0].ipv4)
        assertEquals("c9d3:cc9b:efb8:2049", one[0].ipv6)
        val both = cards(listOf(named, pdu(5, 9, "internet.example", "10.0.0.7", "c9d3:cc9b:efb8:2049", "4000 Mbps", 1)), internet, ims)
        assertEquals(listOf("4 5 ims 384 Kbps", "5 9 internet.example 4000 Mbps"), both.lines())
        assertEquals(listOf(true, true), both.map { it.agreed })
    }

    @Test
    fun whatNasLeftOutComesFromAndroid() {
        // Only the identity is left of a session whose call was set up and ended before anything else was said of it.
        val given = ims.copy(apn = "IMS", pduSession = 2, sst = 1, flows = listOf(QosFlow(503, "5", nrQos = true), QosFlow(504, "1", guaranteedDownKbps = 53, nrQos = true)))
        val card = cards(listOf(pdu(2)), given).single()
        assertEquals(listOf(2, "5", "IMS", 1), listOf(card.identity, card.qosClass, card.name, card.sst))
        assertEquals("200e:6ddf:7963:d652", card.ipv6)
        assertEquals(listOf(504), card.dedicated.map { it.id })
        // Without its number on Android's side it is one of the connections, and nothing tells which.
        assertEquals(listOf("– – web –", "– – IMS –"), cards(listOf(pdu(1)), internet.copy(apn = "web"), ims.copy(apn = "IMS")).lines())
        assertEquals(listOf("1 – – –"), cards(listOf(pdu(1))).lines())
        // A call's flow tells the IMS session.
        val call = PduSession(1, null, null, null, null, null, null, null, null, qosFlows = listOf(NrQosFlow(1, 1, "53 Kbps", "53 Kbps")))
        assertEquals(listOf("– – web –", "1 – IMS –"), cards(listOf(call), internet.copy(apn = "web"), ims.copy(apn = "IMS")).lines())
        // Its rates alone are kept in a card of their own.
        assertEquals(listOf("– – web –", "1 – – 1 Mbps"), cards(listOf(pdu(1, ambr = "1 Mbps")), internet.copy(apn = "web")).lines())
    }

    @Test
    fun theNetworksOwnValuesHold() {
        // An older list of Android's: another address, no APN.
        val named = listOf(pdu(5, 9, "internet.example", "10.0.0.8", "1:2:3:4"), pdu(6, 5, "ims", ipv6 = "5:6:7:8"))
        val shown = cards(named, internet, ims)
        assertEquals(listOf("5 9 internet.example –", "6 5 ims –"), shown.lines())
        assertEquals("10.0.0.8", shown[0].ipv4)
        // Both sessions with the same interface identifier: the APN's kind tells them apart.
        val same = listOf(pdu(1, 5, "ims.mnc001.mcc262.gprs", ipv6 = "0:0:0:2"), pdu(2, 9, "internet.mnc001.mcc262.gprs", ipv6 = "0:0:0:2"))
        val links = arrayOf(internet.copy(ipv4 = null, ipv6 = "2001:db8:0:1::2", qci = "9"), ims.copy(ipv6 = "2001:db8:0:2::2", qci = "5"))
        assertEquals(listOf("5", "9"), cards(same.map { pdu(it.identity, null, it.dnn, ipv6 = it.ipv6) }, *links).map { it.qosClass })
    }

    @Test
    fun aClassOfAndroidsOwn() {
        assertEquals("9", internet.copy(qci = "9", flows = listOf(QosFlow(1, "7"))).ownClass)
        assertEquals("5", ims.copy(qci = "0", flows = listOf(QosFlow(503, "5"), QosFlow(504, "1"))).ownClass)
        // Two without a guaranteed rate: nothing tells the default one.
        assertNull(ims.copy(flows = listOf(QosFlow(503, "5"), QosFlow(504, "9"))).ownClass)
        assertNull(ims.copy(flows = listOf(QosFlow(504, "1"))).ownClass)
    }

    @Test
    fun interfaceIdentifiers() {
        assertEquals("c9d3:cc9b:efb8:2049", ipv6Interface("2001:db8:0:1:C9D3:cc9b:efb8:2049"))
        assertEquals("0:0:0:2", ipv6Interface("2001:db8::2"))
        assertEquals("0:0:0:2", ipv6Interface("0000000000000002"))
        assertEquals("6cd3:4cf8:901d:a10d", ipv6Interface("6cd34cf8901da10d"))
        assertEquals("1:2:3:4", ipv6Interface("1:2:3:4"))
        assertEquals("0:0:0:1", ipv6Interface("fe80::1%rmnet0"))
        assertNull(ipv6Interface(""))
    }

    @Test
    fun theSessionsNumberAndSliceFromTheRadioLog() {
        fun call(tail: String) = DataCallQos.parse("DataCallResponse: { cause=0 cid=10 ifname=rmnet_data9 $tail}").single()
        val telephony = call("handoverFailureMode=legacy pduSessionId=2 defaultQos=null sliceInfo=SliceInfo{mSliceServiceType=EMBB, mSliceDifferentiator=-1, mMappedHplmnSliceServiceType=NONE} ")
        assertEquals(listOf(2, 1, null), listOf(telephony.pduSession, telephony.sst, telephony.sd))
        val radio = DataCallQos.parse("SetupDataCallResult{cid: 10, pduSessionId: 5, sliceInfo: SliceInfo{sliceServiceType: 1, sliceDifferentiator: 171, mappedHplmnSst: 0}, trafficDescriptors: []}").single()
        assertEquals(listOf(5, 1, "0000AB"), listOf(radio.pduSession, radio.sst, radio.sd))
        // 0, −1 and NONE: not given.
        val none = call("pduSessionId=0 sliceInfo=SliceInfo{mSliceServiceType=NONE, mSliceDifferentiator=-1} ")
        assertEquals(listOf(null, null, null), listOf(none.pduSession, none.sst, none.sd))
        assertNull(call("pduSessionId=0 sliceInfo=null ").sst)

        val link = ims.copy(pduSession = 5, sst = 1, sd = "0000AB")
        assertEquals(link, (ShellLogs.log(ShellLogs.links(1, 1, 1, listOf(link))) as ShellLinks).links.single())
        assertEquals(ims, (ShellLogs.log(ShellLogs.links(1, 1, 1, listOf(ims))) as ShellLinks).links.single())
    }
}
