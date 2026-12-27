package com.efira.app.modem.mtk

import com.efira.app.modem.qc.QcLogRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Classic trace from a Helio A22 (MT6761, MOLY.LR12A): its md1_mdmlayout lines verbatim, the RRC messages the helper
 * extracted with them (Telekom.de cells; no NAS, as it carries subscriber identities), and one EM_EL1_STATUS_IND of
 * SIM 1 (B3 1300 / 429; Android read −95 dBm at the same time).
 */
class MtkTraceTest {
    private val layout = MtkLayout.parse(
        sequenceOf(
            "###### VER 2.0 ######",
            "#OTA_INFO",
            "OTA_TRACE_ID_OFFSET, 0, 4",
            "ERRC_SYS_MIB_PEER(701497361), OTA_MSG_OFFSET, 18",
            "ERRC_SYS_MIB_PEER(701497361), PARAM_0, 8, 4",
            "ERRC_SYS_SIB1_PEER(701497362), OTA_MSG_OFFSET, 18",
            "ERRC_MSG_RRC_CONN_SETUP(693109174), OTA_MSG_OFFSET, 18",
            "#GLOBAL_ID",
            "PROTOCOL_SECTION__NAS(400)",
            "#MSG_INFO",
            "MSG_ID_OFFSET, 6, 2",
            "MSG_ID_EM_AS_FAIL_INFO_IND(16195), em_info, 24, 4",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_cc_count, 28, 1",
            "MSG_ID_EM_EL1_STATUS_IND(16370), cell_info[0].band, 32, 1",
            "MSG_ID_EM_EL1_STATUS_IND(16370), cell_info[0].dl_bw, 34, 1",
            "MSG_ID_EM_EL1_STATUS_IND(16370), cell_info[0].pci, 40, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), cell_info[0].earfcn, 44, 4",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].dl_rsrp[0], 132, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].dl_rsrp[1], 134, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].rsrp, 144, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].rsrq, 146, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].sinr, 148, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].cqi_cw0, 154, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].ri, 158, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].DL_Tput, 160, 4",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].DL_Imcs, 172, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].DL_rb, 174, 2",
            "MSG_ID_EM_EL1_STATUS_IND(16370), dl_info[0].DL_bler, 178, 2",
        ),
    )

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun layoutReadsOtaAndWantedMessages() {
        assertEquals(mapOf(701497361 to "ERRC_SYS_MIB_PEER", 701497362 to "ERRC_SYS_SIB1_PEER", 693109174 to "ERRC_MSG_RRC_CONN_SETUP"), layout.ota)
        assertEquals(16370, layout.idOf(MtkEm.EL1_STATUS))
        assertNull(layout.message(16195))
    }

    @Test
    fun traceNamesGiveChannels() {
        fun channel(name: String) = MtkSignal.code(name)?.let { MtkSignal.log(QcLogRaw(1, 0, 1, it, byteArrayOf(0)))?.channel }
        assertEquals("BCCH-BCH", channel("ERRC_SYS_MIB_PEER"))
        assertEquals("BCCH-DL-SCH", channel("ERRC_SYS_SIB1_PEER"))
        assertEquals("BCCH-DL-SCH", channel("ERRC_RRC_SI"))
        assertEquals("PCCH", channel("ERRC_RRC_PAGING"))
        assertEquals("UL-CCCH", channel("ERRC_MSG_RRC_CONN_REQ"))
        assertEquals("DL-CCCH", channel("ERRC_MSG_RRC_CONN_SETUP"))
        assertEquals("UL-DCCH", channel("ERRC_MSG_RRC_CONN_RECONF_CMP"))
        assertEquals("UL-DCCH", channel("ERRC_RCM_UE_CAP_INF_PEER"))
        assertEquals("DL-DCCH", channel("ERRC_RCM_UE_CAP_ENQ_PEER"))
        assertEquals("DL-DCCH", channel("ERRC_MSG_RRC_REL"))
        assertEquals("UL-DCCH", channel("MOB_PEER_TRC_MEAS_REPORT_PCELL"))
        assertEquals("UL-DCCH", channel("MOB_PEER_TRC_MEAS_REPORT_NCELL_PCELL"))
        assertEquals("UL-DCCH", channel("MOB_PEER_TRC_INTERFREQ_RSTD_MEAS_IND"))
        assertEquals("DL-DCCH", channel("MOB_PEER_TRC_LOG_MEAS_CONFIG"))
        // As a modem of the 5G generation names them.
        assertEquals("UL-DCCH", channel("MOB_PEER_TRC_MEAS_REPORT_NCELL_PCELL_USIROTA"))
        assertEquals("DL-CCCH", channel("MOB_PEER_TRC_CONN_REJ"))
        assertEquals("PCCH", channel("ERRC_LCEL_PEER_TRC_PAGING_PCELL_USIROTA"))
        assertEquals(MtkSignal.EMM_UP, MtkSignal.code("EMM_NASMSG_PEER_ATTACH_REQUEST_USIROTA"))
        assertEquals(MtkSignal.EMM_UP, MtkSignal.code("EMM_NASMSG_PEER_ATTACH_REQUEST"))
        assertEquals(MtkSignal.EMM_DOWN, MtkSignal.code("EMM_NASMSG_PEER_ATTACH_ACCEPT"))
        assertEquals(MtkSignal.EMM_UP, MtkSignal.code("EMM_NASMSG_PEER_UL_NAS_TRANSPORT"))
        assertEquals(MtkSignal.ESM_UP, MtkSignal.code("ESM_TRACE_SEND_AIR_MSG"))
        assertNull(MtkSignal.code("ERRC_SYS_SIB1_SI_ASN1_DEC_ERR"))
        assertNull(MtkSignal.code("SMSAL_NW_TO_MS_PEER_MSG"))
    }

    @Test
    fun messagesAsTheHelperCutThem() {
        fun name(trace: String, pdu: String) = MtkSignal.log(QcLogRaw(1, 0, 1, MtkSignal.code(trace)!!, hex(pdu)))?.name
        assertEquals("Master Information Block", name("ERRC_SYS_MIB_PEER", "a86c00"))
        assertEquals("System Information Block Type 1", name("ERRC_SYS_SIB1_PEER", "48498805c0f902b7e0581860a0818458d82a4950180605241560"))
        assertEquals("RRC Connection Setup", name("ERRC_MSG_RRC_CONN_SETUP", "68129808fdce0183b0ba083b83ff44ae618531c3824108508b5fa0103600"))
        assertEquals("RRC Connection Release", name("ERRC_MSG_RRC_REL", "2802"))
        assertEquals("RRC Connection Reconfiguration Complete", name("ERRC_MSG_RRC_CONN_RECONF_CMP", "1200"))
        assertEquals("Measurement Report", name("MOB_PEER_TRC_MEAS_REPORT_PCELL", "0802b330"))
        assertEquals("Measurement Report", name("MOB_PEER_TRC_MEAS_REPORT_NCELL", "0814333007752e"))
        assertEquals("Measurement Report", name("MOB_PEER_TRC_MEAS_REPORT_EARFCN", "0813305c03fda508"))
    }

    @Test
    fun equalMessagesInARowAreTheirOwn() {
        val repeats = MtkSignal.Repeats()
        val complete = hex("1200")
        fun again(trace: String, pdu: ByteArray, at: Long) = repeats.again(trace, MtkSignal.code(trace)!!, pdu, at)
        // The same trace: the network's next reconfiguration, answered with the same two bytes.
        assertEquals(false, again("ERRC_MSG_RRC_CONN_RECONF_CMP", complete, 1_000))
        assertEquals(false, again("ERRC_MSG_RRC_CONN_RECONF_CMP", complete, 1_200))
        // Another trace of it: the same message.
        assertEquals(true, again("ERRC_RRC_CONN_RECONF_CMP", complete, 1_201))
        assertEquals(false, again("ERRC_MSG_RRC_CONN_RECONF_CMP", complete, 1_300))
        // Broadcast read again.
        val mib = hex("a86c00")
        assertEquals(false, again("ERRC_SYS_MIB_PEER", mib, 1_000))
        assertEquals(true, again("ERRC_SYS_MIB_PEER", mib, 1_100))
        assertEquals(false, again("ERRC_SYS_MIB_PEER", mib, 2_700))
    }

    @Test
    fun el1StatusOfSim1() {
        val message = layout.message(16370)!!
        val carriers = MtkEm.el1Status(message, hex(EL1))
        assertEquals(1, carriers.size)
        val pcell = carriers[0]
        assertEquals(3, pcell.band)
        assertEquals(429, pcell.pci)
        assertEquals(1300, pcell.earfcn)
        assertEquals(20000, pcell.bandwidthKhz)
        assertNotNull(pcell.rsrp)
        assertEquals(true, pcell.rsrp!! in -100.0..-85.0)
        assertEquals(2, pcell.rsrpRx.size)
    }

    /** The same cell a moment after the modem moved to it: nothing measured, the MIB not read. */
    @Test
    fun aCellNotMeasuredYetHasNoLevels() {
        val pcell = MtkEm.el1Status(layout.message(16370)!!, hex(EL1_EMPTY)).single()
        assertEquals(listOf(1, 477, 100), listOf(pcell.band, pcell.pci, pcell.earfcn))
        assertNull(pcell.bandwidthKhz)
        assertNull(pcell.rsrp)
        assertNull(pcell.rsrq)
        assertNull(pcell.sinr)
        assertEquals(emptyList<Double>(), pcell.rsrpRx)
        // A weak cell that is measured keeps its −140.
        val weak = hex(EL1_EMPTY).also { it[148] = 0; it[149] = 0 }
        assertEquals(-140.0, MtkEm.el1Status(layout.message(16370)!!, weak).single().rsrp!!, 0.0)
    }

    private companion object {
        const val EL1 = "f0020b004000f23f84030000306f52620000000001008403f9000000010100000302c800ffff0000ad01000014050000e64600000004000000000000ffff00ffffff0000000000000000000000040000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000abffa9ffa4ffa1fff9fff9ff13001000a4fff9ff110000000000ffffffff0000000000000000000000000000ffff000000000000ffff000000000000000000000000000000000000000000ffffffff000000000000000000000000000000000000000000000000000000000000001300a6fffcff1600010074ff74ff74ff74ffecffecffecffecff74ffecffecff00000000ffffffff00000000000000000000000000000000000000000000ffff0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000074ffecffecff0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000ceffceffceffceff00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000ceffceffceffceffceffceff0000a4ffa1ff01ffceffffff00000000ceff000000000000000000000000000000000000000000000000000000000000000000000000ceffceffceffceff00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000ceffceffceffceffceffceffff0001ff01ff01ff0000000000000000ceff000000000000000000000000000000000000000000000000000000000000000000000000010000000600c80300000400fdff0000f0ff0000c30100007d04740440fc40fc00000000000000000100000000000000160000000000000000000000e2ff0000ddfd00001a000000"

        const val EL1_EMPTY = "f1020b004000f23f84030000187b52620000000001008403f90000000101000001000e00ffff0000dd01000064000000d05200000000000000000000ffff00ffffff000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000074ff74ff74ff74ffecffecffecffecff74ffecffecff00000000ffffffff0000000000000000000000000000ffff000000000000ffff0000"
    }
}
