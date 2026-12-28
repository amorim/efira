package com.efira.app.modem.shizuku

import com.efira.app.modem.CallLink
import com.efira.app.modem.CellRole
import com.efira.app.modem.ImsVoice
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.qc.DebugDrx
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.SourceTotals
import com.efira.app.modem.qc.downMbps
import com.efira.app.modem.qc.downMbpsOf
import com.efira.app.modem.qc.lteTxPower
import com.efira.app.modem.qc.toJson
import com.efira.app.modem.qc.upMbps
import com.efira.app.modem.qc.upMbpsOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** `*#0011#` screens: the log's framing, the kind of each real layout, the figures read, and the merge. */
class SamsungServiceModeTest {
    private val at = 1_797_762_380_000L

    private fun read(rows: List<String>) = ServiceModeParser.read(ServiceModeScreen(at, rows))

    @Test
    fun logCompletesAScreenOnlyWhenTheNextStartsOrAfterAQuietGap() {
        val log = ServiceModeLog()
        val rows = ServiceModeScreens.S26_NR_SA
        val first = ServiceModeScreens.log(rows, 1_797_762_380)
        // Rows of a screen in progress complete nothing.
        for (line in first) assertNull(log.onLine(line))
        assertNull(log.snapshot().screen)
        // Quiet for less than the gap: still open; past it, complete.
        assertNull(log.settle(1_797_762_380_000L + ServiceModeLog.QUIET_MS - 1))
        val settled = log.settle(1_797_762_380_000L + ServiceModeLog.QUIET_MS)!!
        assertEquals(rows, settled.lines)
        assertEquals(1_797_762_380_000L, settled.atMs)

        // The next screen's row 0 completes the one before it.
        val second = ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA_EARLIER, 1_797_762_381)
        for (line in second) log.onLine(line)
        val done = log.onLine(ServiceModeScreens.log(rows, 1_797_762_382).first())!!
        assertEquals(ServiceModeScreens.S26_NR_SA_EARLIER, done.lines)

        // onDestroy ends everything.
        log.onLine(ServiceModeScreens.destroyed(1_797_762_383))
        assertTrue(log.destroyedNow)
        assertNull(log.snapshot().screen)
        // Rows are trimmed of spaces and padding underscores.
        log.onLine(" 1797762384.000  1  1 I ModemServiceMode: Line 0 :  [1] SIM1 INFORMATION__ ")
        assertEquals(listOf("[1] SIM1 INFORMATION"), log.settle(1_797_762_385_000L)!!.lines)
        // Other tags, other forms and lines without a time are not rows.
        val before = log.snapshot().rows
        log.onLine("1797762386.000  1  1 I ModemServiceModeX: Line 0 : BASIC INFORMATION")
        log.onLine("1797762386.000  1  1 I ModemServiceMode: Update!")
        log.onLine("ModemServiceMode: Line 0 : BASIC INFORMATION")
        log.onLine("--------- beginning of main")
        assertEquals(before, log.snapshot().rows)
        // A fraction of any length is read as milliseconds.
        log.onLine("1797762387.5  1  1 I ModemServiceMode: Line 0 : BASIC INFORMATION")
        assertEquals(1_797_762_387_500L, log.settle(1_797_762_388_000L)!!.atMs)
    }

    /** An Exynos LTE page with these CA rows, merged into Android's [cells] of its serving cell. */
    private fun merged(ca: List<String>, vararg cells: RadioCell): SimRadio {
        val page = listOf(
            "LTE-BASIC Info", "Band:7 BW: 15MHz", "DL & UL Frequency: 3025 / 21025", "MIMO Mode/MIMO RI: 4x4 / 2", "ServingCellID:0x1000001PCI:1", "Home PLMN: 001 01",
            "Registered PLMN: 001 01", "RSRP:-98 RSRQ:-8 RSSI:-69", "TAC:1 SINR: 11", "RRC: CONNECTED", "PCell TM:4",
        ) + ca + listOf("LTE TP ALL DL:42Mbps,UL:2Mbps")
        val report = read(page).report!!
        val sim = SimRadio(1, 0, "Test", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 1, arfcn = 3_025)) + cells)
        return report.mergeInto(Reading.Cells(RadioSnapshot(SourceKind.SHIZUKU, at, listOf(sim)))).reading.snapshot.sims.single()
    }

    private fun scell(earfcn: Int, pci: Int, rsrp: Double? = null, rsrq: Double? = null) =
        RadioCell(Rat.LTE, CellRole.SECONDARY, pci = pci, arfcn = earfcn, bandwidthKhz = 20_000, rsrp = rsrp, rsrq = rsrq)

    private fun SimRadio.listed() = cells.filter { it.role == CellRole.SECONDARY }.map { it.arfcn!!.toLong() to it.pci!! }

    private fun SimRadio.carried() = diag!!.carriers.filter { it.slot > 0 }.sortedBy { it.slot }.map { it.earfcn!! to it.pci!! }

    @Test
    fun cellsAndCarriersAreOneListInThePagesOrder() {
        // Android lists the SCells in an order of its own.
        val two = listOf(
            "CA:ACTIVATED, SC_NUM:2", "ULCA:NONE, UL_SC_NUM:0",
            "(S1)BAND:40,BW:20Mhz,DL:39300", "(S1)PCI:  0, TM:4", "(S1)RSRP:-107,RSRQ: -8,SINR: 12",
            "(S2)BAND:3,BW:20Mhz,DL:1500", "(S2)PCI:  1, TM:4", "(S2)RSRP:-92,RSRQ: -9,SINR: 14",
        )
        val both = merged(two, scell(1_500, 1), scell(39_300, 0))
        assertEquals(listOf(39_300L to 0, 1_500L to 1), both.listed())
        assertEquals(both.listed(), both.carried())

        // One activated: the page leaves the other out, Android has it, and so do both lists.
        val one = listOf("CA:ACTIVATED, SC_NUM:1", "(S1)ULCA ACT, BAND:3", "(S1)BAND:3,BW:20Mhz,DL:1500", "(S1)PCI:  1, TM:4", "(S1)RSRP:-92,RSRQ: -9,SINR: 14")
        val left = merged(one, scell(499, 257, rsrp = -101.0), scell(1_500, 1))
        assertEquals(listOf(1_500L to 1, 499L to 257), left.listed())
        assertEquals(left.listed(), left.carried())
        val other = left.diag!!.carriers.single { it.earfcn == 499L }
        assertEquals(1, other.state)
        assertEquals(-101.0, other.rsrp!!, 0.0)
        assertEquals(true, left.diag!!.ulCa)

        // Before the page has any of them; without one in either list there is none.
        assertEquals(listOf(1_500L to 1), merged(listOf("CA:NONE, SC_NUM:0"), scell(1_500, 1)).carried())
        assertEquals(emptyList<Pair<Long, Int>>(), merged(listOf("CA:NONE, SC_NUM:0")).carried())
    }

    @Test
    fun anScellsLevelsAreOnlyThoseMeasured() {
        // Just activated: `0,0` for none. The last level Android has stands in; nothing else does.
        val fresh = listOf(
            "CA:ACTIVATED, SC_NUM:2", "(S1)BAND:40,BW:20Mhz,DL:39300", "(S1)PCI:  0, TM:4", "(S1)RSRP:  0,RSRQ:  0,SINR: 12",
            "(S2)BAND:3,BW:20Mhz,DL:1500", "(S2)PCI:  1, TM:4", "(S2)RSRP:  0,RSRQ:  0,SINR:--",
        )
        val sim = merged(fresh, scell(1_500, 1, rsrp = -92.0, rsrq = -8.0), scell(39_300, 0))
        val (first, second) = sim.cells.filter { it.role == CellRole.SECONDARY }
        assertNull(first.rsrp)
        assertNull(first.rsrq)
        assertEquals(12.0, first.sinr!!, 0.0)
        assertEquals(-92.0, second.rsrp!!, 0.0)
        assertEquals(-8.0, second.rsrq!!, 0.0)
        for (carrier in sim.diag!!.carriers.filter { it.slot > 0 }) {
            val cell = sim.cells.single { it.arfcn!!.toLong() == carrier.earfcn && it.pci == carrier.pci }
            assertEquals(cell.rsrp, carrier.rsrp)
            assertEquals(cell.rsrq, carrier.rsrq)
        }
        // Configured only: a serving cell with the page's levels, whether Android has it or not.
        val added = listOf("CA:ADDED, SC_NUM:1", "(S1)BAND:40,BW:20Mhz,DL:39300", "(S1)PCI:  0, TM:4", "(S1)RSRP:-108,RSRQ: -8,SINR:--")
        assertEquals(-108.0, merged(added, scell(39_300, 0)).cells.single { it.role == CellRole.SECONDARY }.rsrp!!, 0.0)
        val alone = merged(added)
        assertEquals(listOf(39_300L to 0), alone.listed())
        assertEquals(alone.listed(), alone.carried())
        assertEquals(1, alone.diag!!.carriers.single { it.slot == 1 }.state)
        assertEquals(NetworkMode.LTE_CA, alone.mode)
    }

    @Test
    fun aChannelHasOneServingCell() {
        // Android still has the SCell's cell before a change, and a neighbour on the PCell's channel taken for an SCell.
        val page = listOf("CA:ADDED, SC_NUM:1", "(S1)BAND:3,BW:20Mhz,DL:1500", "(S1)PCI:  7, TM:4", "(S1)RSRP:-92,RSRQ: -9,SINR:--")
        val sim = merged(page, scell(1_500, 1, rsrp = -95.0), scell(3_025, 62), scell(499, 257))
        assertEquals(listOf(1_500L to 7, 499L to 257), sim.listed())
        assertEquals(sim.listed(), sim.carried())
        val before = sim.cells.single { it.arfcn == 1_500 && it.pci == 1 }
        assertEquals(CellRole.NEIGHBOUR, before.role)
        assertEquals(-95.0, before.rsrp!!, 0.0)
        assertNull(before.bandwidthKhz)
    }

    @Test
    fun snapdragonNsaListsTheScellsOfBothLegs() {
        val r = read(ServiceModeScreens.S_LTE_NSA_CA)
        val report = r.report!!
        assertEquals(
            listOf(ServiceModeNrScc(id = 1, active = null, arfcn = 517_210, pci = 215, band = 38, bandwidthKhz = 20_000)),
            report.nrSecondaries,
        )
        assertTrue(r.unmatched.none { it.startsWith("S1>") || it.startsWith("Band/BW") })

        // Beside an NR leg Android lists none of the SCells: the LTE ones are among the neighbours, n38 is nowhere.
        fun heard(earfcn: Int, pci: Int, rsrp: Double) = RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = pci, arfcn = earfcn, rsrp = rsrp, rsrq = -12.0)
        val android = lteSim(215, 1_650, "222", "88").let { sim ->
            sim.copy(
                mode = NetworkMode.NR_NSA,
                cells = sim.cells + RadioCell(Rat.NR, CellRole.SECONDARY) + heard(1_650, 241, -98.0) + heard(6_200, 162, -101.0) + heard(6_200, 122, -107.0) + heard(100, 215, -107.0),
            )
        }
        val sim = report.mergeInto(readingOf(android)).reading.snapshot.sims.single()
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val lte = sim.secondary.filter { it.rat == Rat.LTE }
        assertEquals(listOf(100 to 215, 6_200 to 162), lte.map { it.arfcn to it.pci })
        assertEquals(listOf(20_000, 10_000), lte.map { it.bandwidthKhz })
        assertEquals(listOf(-102.0, -103.0), lte.map { it.rsrp })
        // The SNR of a configured SCell is the last activation's.
        assertTrue(lte.all { it.sinr == null })
        assertEquals(listOf(1_650 to 241, 6_200 to 122), sim.cells.filter { it.role == CellRole.NEIGHBOUR }.map { it.arfcn to it.pci })

        val nr = sim.secondary.filter { it.rat == Rat.NR }
        assertEquals(listOf(638_016 to 215, 517_210 to 215), nr.map { it.arfcn to it.pci })
        assertEquals(listOf(78 to 60_000, 38 to 20_000), nr.map { it.band to it.bandwidthKhz })
        assertEquals(listOf(-103.0, null), nr.map { it.rsrp })

        val diag = sim.diag!!
        assertEquals(listOf(2, 1, 1), diag.carriers.map { it.state })
        assertEquals(listOf(9.4, null, null), diag.carriers.map { it.sinr })
        assertEquals(listOf(true, false), diag.nr.map { it.pcell })
        assertEquals(listOf(60, 20), diag.nr.map { it.bandwidthMhz })
        // No leg on the page: nor its SCells.
        val left = ServiceModeScreens.S_LTE_NSA_CA.map { if (it.startsWith("NR") && !it.startsWith("NR_Num")) it.substringBefore(":") + ": --" else it }
        assertTrue(read(left).report!!.nrSecondaries.isEmpty())
    }

    @Test
    fun nrNeighboursOfAConnection() {
        val near = listOf("Neighbor Cell Info", "ARFCN/PCI/RSRP/RSRQ", "630624/6/-100/-13", "0/0/0/0", "0/0/0/0", "DSS Status:0")
        fun neighbours(vararg cells: RadioCell) = merged(near, *cells).cells.filter { it.rat == Rat.NR }
        val cell = neighbours().single()
        assertEquals(CellRole.NEIGHBOUR, cell.role)
        assertEquals(630_624 to 6, cell.arfcn to cell.pci)
        assertEquals(-100.0 to -13.0, cell.rsrp to cell.rsrq)
        // Android's own row of it takes the level; what serves is no neighbour.
        assertEquals(-100.0, neighbours(RadioCell(Rat.NR, CellRole.NEIGHBOUR, pci = 6, arfcn = 630_624, rsrp = -90.0)).single().rsrp!!, 0.0)
        assertEquals(-80.0, neighbours(RadioCell(Rat.NR, CellRole.SECONDARY, pci = 6, arfcn = 630_624, rsrp = -80.0)).single().rsrp!!, 0.0)
        // In idle the rows are the last connection's.
        val idle = ServiceModeScreens.E_LTE_CA.filterNot { it.startsWith("RRC:") } + listOf("RRC: IDLE") + near
        assertEquals(emptyList<ServiceModeNrNeighbour>(), read(idle).report!!.nrNeighbours)
    }

    @Test
    fun theCallsCodecOfEveryLayout() {
        fun call(page: List<String>, vararg rows: String) = read(page + rows).report!!.call
        fun both(codec: String?) = SpeechCodecs(codec, codec)
        // Snapdragon: one row, or the rate on the next one.
        val lte = ServiceModeScreens.S_LTE_CA
        assertNull(read(lte).report!!.call)
        assertNull(call(lte, "AJB Init_buf:0 ms"))
        assertEquals(ServiceModeCall(both("EVS-SWB 24.4")), call(lte, "FINAL IMEI Certi: PASS", "EVS:SWB", "24.4 kbit/s", "AJB Init_buf:59 ms"))
        assertEquals(ServiceModeCall(both("EVS-FB 128")), call(lte, "EVS:FB 128 kbit/s", "AJB Init_buf:60 ms"))
        assertEquals(ServiceModeCall(both("EVS-WB 13.2")), call(ServiceModeScreens.S26_NR_SA, "EVS:WB 13.2 kbit/s Ch-Aware Mo"))
        assertEquals(ServiceModeCall(both("AMR-WB 23.85")), call(lte, "AMR:WB 23.85 kbit/s"))
        assertEquals(ServiceModeCall(both("AMR 12.2")), call(lte, "AMR:NB 12.2 kbit/s"))
        // No rate, or one the codec has not: the codec alone.
        assertEquals(ServiceModeCall(both("EVS-SWB")), call(lte, "EVS:SWB", "AJB Init_buf:59 ms"))
        assertEquals(ServiceModeCall(both("AMR-WB")), call(lte, "AMR:WB 24.4 kbit/s"))
        // MediaTek's row without a call.
        assertNull(call(ServiceModeScreens.M_NR_SA, "UNKNOWN - kbit/s", "No Active calls"))

        // Exynos: each way apart, with the access and who called; a long codec name loses its bracket.
        val exynos = ServiceModeScreens.E_LTE_CA
        assertNull(read(exynos).report!!.call)
        assertEquals(
            ServiceModeCall(SpeechCodecs("EVS-FB 24.4", "EVS-FB 32"), ImsVoice.NR, outgoing = true),
            call(ServiceModeScreens.E_NR_SA, "RAT:MO VoNR, CODEC:EVS_FB(48K)", "VC:DL : 24.400k, UL : 32.000k", "RX:IN:   0, TX:OUT:   1"),
        )
        assertEquals(ServiceModeCall(both("EVS-SWB 24.4"), ImsVoice.LTE, outgoing = false), call(exynos, "RAT:MT VoLTE, CODEC:EVS_SWB(32K", "VC:DL : 24.400k, UL : 24.400k"))
        assertEquals(ServiceModeCall(both("AMR-WB 12.65"), ImsVoice.NR, outgoing = true), call(exynos, "RAT:MO VoNR, CODEC:AMR_WB(16K)", "VC:DL : 12.650k, UL : 12.650k"))
        assertEquals(ServiceModeCall(both("AMR 12.2"), ImsVoice.LTE, outgoing = true), call(exynos, "RAT:MO VoLTE, CODEC:AMR_NB(8K)", "VC:DL : 12.200k, UL : 12.200k"))
        // The older form names the bandwidth; the rate tells the codec, where only one has it.
        assertEquals(ServiceModeCall(both("EVS-SWB 24.4"), ImsVoice.LTE), call(exynos, "VC : 24.400(VOLTE SWB)", "WB_AMR"))
        assertEquals(ServiceModeCall(both("AMR-WB 23.85"), ImsVoice.LTE), call(exynos, "VC : 23.850(VOLTE WB)"))
        assertEquals(ServiceModeCall(both(null), ImsVoice.LTE), call(exynos, "VC : 5.900(VOLTE NB)"))

        // Two spaces before the rate, as an SM8550 prints it in VoNR and VoLTE.
        assertEquals("AMR 12.2", call(ServiceModeScreens.S_NR_SA_LOADED, "AMR:NB  12.2 kbit/s")!!.codecs.down)
        assertEquals("EVS-WB 24.4", call(ServiceModeScreens.S_LTE_CA_LOADED, "EVS:WB  24.4 kbit/s")!!.codecs.up)
        // A 2G page's own `RAT: GSM(2G), Band:…` and codec rows are no IMS call.
        assertNull(call(ServiceModeScreens.S_GSM_900, "AMR-NB 7.40 kbit /s"))
        assertNull(read(ServiceModeScreens.E_GSM).report!!.call)
    }

    @Test
    fun aCallGoesIntoTheReadingAndTheLog() {
        val report = read(ServiceModeScreens.E_LTE_CA + listOf("RAT:MO VoLTE, CODEC:EVS_SWB(32K)", "VC:DL : 24.400k, UL : 13.200k")).report!!
        val cell = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = report.primary!!.pci, arfcn = report.primary.earfcn)
        val sim = SimRadio(1, 0, "Test", NetworkMode.LTE, listOf(cell))
        val merged = report.mergeInto(Reading.Cells(RadioSnapshot(SourceKind.SHIZUKU, at, listOf(sim)))).reading
        val diag = merged.snapshot.sims.single().diag!!
        assertEquals(SpeechCodecs("EVS-SWB 24.4", "EVS-SWB 13.2"), diag.speech)
        assertEquals(CallLink(null, null, null, ImsVoice.LTE, outgoing = true), diag.callLink)
        val logged = DiagStats.parse(JSONObject(merged.stats.getValue(0)))!!
        assertEquals(diag.speech, logged.speech)
        assertEquals(diag.callLink, logged.callLink)
    }

    @Test
    fun levelsOfASimNotMeasuredAreNotRead() {
        // The other SIM is in a call: every level at the bottom of its scale, RSRP as it was.
        val idle = ServiceModeScreens.E_LTE_CA_CONFIGURED.map {
            when {
                it.startsWith("RSRP:") -> "RSRP:-100 RSRQ:-20 RSSI:-113"
                it.startsWith("TAC:") -> "TAC:4321 SINR: -30"
                else -> it
            }
        }
        val report = read(idle).report!!
        val cell = report.primary!!
        assertEquals(listOf(null, null, null, null), listOf(cell.rsrp, cell.rsrq, cell.rssi, cell.sinr))
        assertEquals(4_321, report.tac)
        assertEquals(39_248, cell.earfcn)
        // A weak cell's RSSI may be as low, above its RSRP.
        val weak = read(idle.map { if (it.startsWith("RSRP:")) "RSRP:-131 RSRQ:-20 RSSI:-113" else it }).report!!.primary!!
        assertEquals(listOf(-131.0, -20.0, -113.0, -30.0), listOf(weak.rsrp, weak.rsrq, weak.rssi, weak.sinr))
    }

    @Test
    fun kindsOfRealLayouts() {
        assertEquals(ServiceModeKind.SNAPDRAGON_NR, ServiceModeParser.kind(ServiceModeScreens.S26_NR_SA))
        assertEquals(ServiceModeKind.MENU, ServiceModeParser.kind(ServiceModeScreens.S26_MENU))
        assertEquals(ServiceModeKind.MENU, ServiceModeParser.kind(ServiceModeScreens.S_MAIN_MENU))
        assertEquals(ServiceModeKind.MENU, ServiceModeParser.kind(listOf("Select STACK")))
        assertEquals(ServiceModeKind.SNAPDRAGON_LTE, ServiceModeParser.kind(ServiceModeScreens.S_LTE_CA))
        assertEquals(ServiceModeKind.SNAPDRAGON_LTE, ServiceModeParser.kind(ServiceModeScreens.S_LTE_SAT))
        assertEquals(ServiceModeKind.SNAPDRAGON_GSM, ServiceModeParser.kind(ServiceModeScreens.S_GSM_900))
        assertEquals(ServiceModeKind.EXYNOS_LTE, ServiceModeParser.kind(ServiceModeScreens.E_LTE_CA))
        assertEquals(ServiceModeKind.EXYNOS_NR, ServiceModeParser.kind(ServiceModeScreens.E_NR_SA))
        assertEquals(ServiceModeKind.EXYNOS_GSM, ServiceModeParser.kind(ServiceModeScreens.E_GSM))
        // MediaTek's own `[1]:2` row is not a menu row.
        assertEquals(ServiceModeKind.MEDIATEK_NR, ServiceModeParser.kind(ServiceModeScreens.M_NR_SA))
        assertEquals(ServiceModeKind.MEDIATEK_LTE, ServiceModeParser.kind(ServiceModeScreens.M_LTE_NSA))
        assertEquals(ServiceModeKind.UNKNOWN, ServiceModeParser.kind(ServiceModeScreens.OLD_GSM))
        // A partial S26 page (its first rows only) has no kind yet.
        assertEquals(ServiceModeKind.UNKNOWN, ServiceModeParser.kind(ServiceModeScreens.S26_NR_SA.take(2)))
    }

    @Test
    fun s26NrSaPageReadsEveryFigureItShowsAndNothingElse() {
        val r = read(ServiceModeScreens.S26_NR_SA)
        assertEquals(ServiceModeKind.SNAPDRAGON_NR, r.kind)
        val report = r.report!!
        assertEquals(1, report.simSlot)
        assertEquals("262", report.mcc)
        assertEquals("02", report.mnc)
        val nr = report.nr!!
        assertEquals(-88.0, nr.rsrp!!, 0.0)
        assertEquals(-11.0, nr.rsrq!!, 0.0)
        assertEquals(19.0, nr.sinr!!, 0.0)
        assertEquals(372_750, nr.arfcn)
        assertEquals(586, nr.pci)
        assertEquals(3, nr.band)
        assertEquals(25_000, nr.bandwidthKhz)
        assertEquals(15, nr.scsKhz)
        assertEquals(3, nr.ssbIndex)
        assertEquals("CONNECTED", nr.rrcState)
        // The page names no channel for its power ("--"): neither PUSCH nor PUCCH.
        assertNull(nr.puschDbm)
        assertNull(nr.pucchDbm)
        assertTrue("NR Tx (no channel)=15 dBm" in r.fields)
        assertTrue("NR_BLER: --" in r.unmatched)
        assertTrue("NR_DL Scheduling: --" in r.unmatched)
        assertTrue("NR_ANT MAX RSRP: -73" in r.unmatched)
    }

    @Test
    fun theLastSecondsBlerAndSlotsWithAGrant() {
        val r = read(ServiceModeScreens.S_NR_SA_LOADED)
        val diag = r.report!!.mergeInto(readingOf(nrSaSim(1, pci = 101))).reading.snapshot.sims.single().diag!!
        val pcell = diag.nr.single { it.pcell == true }
        assertEquals(listOf(10.95, 84.05, null), listOf(pcell.bler, pcell.dlSlots, pcell.dlGrants))
        // They are the PCell's alone.
        assertTrue(diag.nr.filter { it.pcell == false }.all { it.bler == null && it.dlSlots == null })
        // In the log and out of it again.
        val again = DiagStats.parse(diag.toJson())
        assertEquals(listOf(10.95, 84.05), again.nr.single { it.pcell == true }.let { listOf(it.bler, it.dlSlots) })
        // Rows that stand still, or mean something else than the modem's own figure of that name.
        for (row in listOf("NR_ANT MAX RSRP: -97", "NR_ANT MIN RSRP: -105", "NR_CDRX: Active")) assertTrue(row, row in r.unmatched)
        assertNull(diag.drx)
    }

    @Test
    fun aSecondWithoutAGrantHasNoBler() {
        fun nr(vararg rows: Pair<String, String>) = read(
            ServiceModeScreens.S_NR_SA_LOADED.map { row -> rows.firstOrNull { row.startsWith(it.first) }?.second ?: row },
        ).report!!.nr!!
        val quiet = nr("NR_DL Scheduling" to "NR_DL Scheduling: 0.00", "NR_BLER" to "NR_BLER: 0.00")
        assertEquals(listOf(null, 0.0), listOf(quiet.bler, quiet.dlSlots))
        // Without the slots there is no telling whether a 0.00 is one.
        val unknown = nr("NR_DL Scheduling" to "NR_DL Scheduling: --")
        assertEquals(listOf(null, null), listOf(unknown.bler, unknown.dlSlots))
        // A window's edges take a full second a little over 100 %; more is no share.
        assertEquals(100.0, read(ServiceModeScreens.S_LTE_NSA_LOADED).report!!.nr!!.dlSlots!!, 0.0)
        assertNull(nr("NR_DL Scheduling" to "NR_DL Scheduling: 655.35").dlSlots)
        assertNull(nr("NR_BLER" to "NR_BLER: 655.35").bler)
        assertEquals(listOf(12.56, 67.44), read(ServiceModeScreens.S_NR_SA_N41).report!!.nr!!.let { listOf(it.bler, it.dlSlots) })
        assertEquals(listOf(null, null), read(ServiceModeScreens.S26_NR_SA).report!!.nr!!.let { listOf(it.bler, it.dlSlots) })
    }

    @Test
    fun theCodecOfACallOn2g() {
        val r = read(ServiceModeScreens.S_GSM_CALL)
        assertEquals("AMR-WB 12.65", r.report!!.gsm!!.codec)
        assertNull(r.report.call)
        assertNull(r.report.gsm.txDbm)
        val serving = RadioCell(Rat.GSM, CellRole.PRIMARY, mcc = "262", mnc = "02", arfcn = 4)
        val diag = r.report.mergeInto(readingOf(SimRadio(2, 1, "Test", NetworkMode.GSM, listOf(serving)))).reading.snapshot.sims.single().diag!!
        assertEquals("AMR-WB 12.65", diag.gsm!!.codec)
        // It is no IMS call's, so that call's page does not come.
        assertNull(diag.speech)
        assertEquals("AMR-WB 12.65", DiagStats.parse(diag.toJson()).gsm!!.codec)
        // The narrow band's row; a page that is idle itself has none, whatever call the row is of.
        fun codec(state: String, row: String) = read(
            ServiceModeScreens.S_GSM_CALL.map { if (it.startsWith("GSM900")) "GSM900 : $state" else if (it.startsWith("AMR-WB")) row else it },
        ).report!!.gsm!!.codec
        assertEquals("AMR 7.4", codec("CONN", "AMR-NB 7.40 kbit /s"))
        assertNull(codec("IDLE", "AMR-WB 12.65 kbit /s"))
        assertNull(codec("CONN", "VOC : AdaptiveRate"))
    }

    @Test
    fun theLtePowerIsThePuschs() {
        val sim = diagOf(ServiceModeScreens.S_LTE_CA_LOADED, lteSim(201, 2850, "262", "02").copy(subscriptionId = 2, slot = 1))
        val diag = sim.diag!!
        assertEquals(listOf(23.0, null, null), diag.carriers.sortedBy { it.slot }.map { it.ulPower })
        assertNull(diag.totals)
        assertEquals(23.0, diag.lteTxPower!!, 0.0)
        // Beside an NR leg each has its own.
        val nsa = read(ServiceModeScreens.S_LTE_NSA_LOADED).report!!
        assertEquals(listOf(21.0, 10.0, null), listOf(nsa.primary!!.puschDbm, nsa.nr!!.pucchDbm, nsa.nr.puschDbm))
        // The modem's own records have a power per channel: not the phone's one.
        assertNull(diag.copy(ratesMeasured = true).lteTxPower)
    }

    @Test
    fun theSnrOfAnScellIsNoSinr() {
        val sim = diagOf(ServiceModeScreens.S_LTE_CA_LOADED, lteSim(201, 2850, "262", "02").copy(subscriptionId = 2, slot = 1))
        val carriers = sim.diag!!.carriers.sortedBy { it.slot }
        assertEquals(listOf(2, 2, 2), carriers.map { it.state })
        assertEquals(listOf(5.0, null, null), carriers.map { it.sinr })
        assertEquals(listOf(-103.0, -105.0, -108.0), carriers.map { it.rsrp })
        assertEquals(listOf(-15.0, -17.0, -20.0), carriers.map { it.rsrq })
    }

    @Test
    fun s26MenuGivesNoReportAndNamesBothSimRows() {
        val r = read(ServiceModeScreens.S26_MENU)
        assertEquals(ServiceModeKind.MENU, r.kind)
        assertNull(r.report)
        val rows = ServiceModeScreens.S26_MENU.map { it.trim() }
        assertEquals(1, rows.indexOfFirst { ServiceModeParser.simRow(1).containsMatchIn(it) })
        assertEquals(2, rows.indexOfFirst { ServiceModeParser.simRow(2).containsMatchIn(it) })
        assertFalse(ServiceModeParser.simRow(2).containsMatchIn("BASIC INFORMATION"))
    }

    @Test
    fun ssbSpacingOfAnotherRangeIsDropped() {
        // n78 with an n257 NR-DC group: 240 kHz is FR2's, not this FR1 cell's.
        val nrdc = read(ServiceModeScreens.S_NR_SA_NRDC).report!!
        assertNull(nrdc.simSlot)
        val nr = nrdc.nr!!
        assertEquals(78, nr.band)
        assertEquals(643_296, nr.arfcn)
        assertEquals(484, nr.pci)
        assertEquals(100_000, nr.bandwidthKhz)
        assertNull(nr.scsKhz)
        assertEquals(-18.0, nr.pucchDbm!!, 0.0)
        assertNull(nr.puschDbm)

        // n261 (FR2): 240 kHz is an SSB spacing there.
        val fr2 = read(ServiceModeScreens.S_LTE_NSA_FR2).report!!.nr!!
        assertEquals(2_071_387, fr2.arfcn)
        assertEquals(261, fr2.band)
        assertEquals(100_000, fr2.bandwidthKhz)
        assertEquals(240, fr2.scsKhz)
        assertEquals(6.0, fr2.pucchDbm!!, 0.0)
    }

    @Test
    fun puschPowerOnlyWhereThePageSaysPusch() {
        val r = read(ServiceModeScreens.S_NR_SA_N41)
        val nr = r.report!!.nr!!
        assertEquals(41, nr.band)
        assertEquals(100_000, nr.bandwidthKhz)
        assertEquals(30, nr.scsKhz)
        assertEquals(22.0, nr.puschDbm!!, 0.0)
        assertNull(nr.pucchDbm)
        assertEquals(-93.0, nr.rsrp!!, 0.0)
        assertTrue("NR RX0 RSRP: -922" in r.unmatched)
        // The SCell block's levels are its own, not the PCell's.
        assertFalse("RSRP : -96  RSRQ: -11" in r.unmatched)
        assertEquals(-96.0, r.report!!.nrSecondaries.single().rsrp!!, 0.0)
    }

    @Test
    fun snapdragonLteWithCa() {
        val r = read(ServiceModeScreens.S_LTE_CA)
        val report = r.report!!
        assertEquals(0, report.simSlot)
        assertEquals(4321, report.tac)
        val p = report.primary!!
        assertEquals(12, p.band)
        assertEquals(10_000, p.bandwidthKhz)
        assertEquals(5110, p.earfcn)
        assertEquals(496, p.pci)
        assertEquals(-56.0, p.rsrp!!, 0.0)
        assertEquals(-8.0, p.rsrq!!, 0.0)
        assertEquals(14.0, p.sinr!!, 0.0)
        val s1 = report.secondaries.getValue(1)
        assertEquals(2, s1.band)
        assertEquals(15_000, s1.bandwidthKhz)
        assertEquals(825, s1.earfcn)
        assertEquals(496, s1.pci)
        assertEquals(-64.0, s1.rsrp!!, 0.0)
        assertNull(s1.sinr)
        // Empty NR rows give no leg; MIMO rows have no defined meaning.
        assertNull(report.nr)
        assertTrue("LTE PUSCH Tx=-13 dBm" in r.fields)
        assertTrue("PCC MIMO Configured=2" in r.fields)
        assertTrue("NR-RSRP: -- SINR: -- RSRQ: --" in r.unmatched)
    }

    @Test
    fun snapdragonLteWithNsaLeg() {
        val report = read(ServiceModeScreens.S_LTE_NSA).report!!
        assertEquals(1, report.simSlot)
        assertNull(report.tac)
        assertEquals(1650, report.primary!!.earfcn)
        val nr = report.nr!!
        assertEquals(528_996, nr.arfcn)
        assertEquals(511, nr.pci)
        assertEquals(41, nr.band)
        assertEquals(90_000, nr.bandwidthKhz)
        assertEquals(30, nr.scsKhz)
        assertEquals(23.0, nr.pucchDbm!!, 0.0)
        assertNull(nr.puschDbm)
        assertEquals(-117.0, nr.rsrp!!, 0.0)
        assertEquals(-13.0, nr.rsrq!!, 0.0)
        assertEquals(14.0, nr.sinr!!, 0.0)
    }

    @Test
    fun lteTxPowerIsNotTakenFromTheCdmaBlock() {
        val r = read(ServiceModeScreens.S_LTE_UNDER_1X)
        val report = r.report!!
        val p = report.primary!!
        assertEquals(901, p.earfcn)
        assertEquals(476, p.pci)
        assertTrue(r.fields.none { it.startsWith("LTE PUSCH Tx") })
        assertNull(p.puschDbm)
        assertTrue("TX pwr : -128 dBm" in r.unmatched)
        // The SCell is only added.
        assertTrue(report.secondaries.values.none { it.active })
    }

    @Test
    fun pccModulationAndMimoAfterTheCaBlock() {
        val r = read(ServiceModeScreens.S_LTE_MOD_AFTER_CA)
        val report = r.report!!
        assertEquals("256QAM", report.dlModulation)
        assertEquals("256QAM", report.ulModulation)
        assertTrue("PCC MIMO Configured=2" in r.fields)
        val s1 = report.secondaries.getValue(1)
        assertEquals(1550, s1.earfcn)
        assertEquals(-81.0, s1.rsrp!!, 0.0)
    }

    @Test
    fun nrWidthWithTheBwpPrintedApart() {
        val page = ServiceModeScreens.S_NR_SA_N41.map { if (it.startsWith("NR_BW")) "NR_BW: 100MHz BWP : 255/-1" else it }
        assertEquals(100_000, read(page).report!!.nr!!.bandwidthKhz)
    }

    @Test
    fun onlyActivatedScellsAndSatelliteLte() {
        // CA-Add rows describe an SCell only added: not read as the PCell's nor as an active SCell.
        val fr2 = read(ServiceModeScreens.S_LTE_NSA_FR2).report!!
        assertEquals(66_986, fr2.primary!!.earfcn)
        assertEquals(-94.0, fr2.primary!!.rsrp!!, 0.0)
        assertTrue(fr2.secondaries.values.none { it.active })
        assertEquals(listOf(2_073_115 to 100_000, 2_074_843 to 100_000), fr2.nrSecondaries.map { it.arfcn to it.bandwidthKhz })

        val sat = read(ServiceModeScreens.S_LTE_SAT).report!!
        assertEquals(ServiceModeKind.SNAPDRAGON_LTE, sat.kind)
        assertEquals("310", sat.mcc)
        assertEquals("830", sat.mnc)
        assertEquals(25, sat.primary!!.band)
        assertEquals(5_000, sat.primary!!.bandwidthKhz)
        assertEquals(8665, sat.primary!!.earfcn)
        assertEquals(231, sat.primary!!.pci)
    }

    @Test
    fun snapdragonGsm() {
        val g900 = read(ServiceModeScreens.S_GSM_900).report!!.gsm!!
        assertEquals(117, g900.arfcn)
        assertEquals(900, g900.bandMhz)
        assertEquals(-84.0, g900.rssiDbm!!, 0.0)
        assertNull(g900.txDbm)
        val g1800 = read(ServiceModeScreens.S_GSM_1800).report!!
        assertEquals(1, g1800.simSlot)
        assertEquals(848, g1800.gsm!!.arfcn)
        assertEquals(1800, g1800.gsm!!.bandMhz)
        assertEquals(-81.0, g1800.gsm!!.rssiDbm!!, 0.0)
    }

    @Test
    fun exynosLteWithCa() {
        val r = read(ServiceModeScreens.E_LTE_CA)
        val report = r.report!!
        assertNull(report.simSlot)
        assertEquals("432", report.mcc)
        assertEquals("35", report.mnc)
        assertEquals(0x1234567L, report.cellId)
        val p = report.primary!!
        assertEquals(1, p.band)
        assertEquals(20_000, p.bandwidthKhz)
        assertEquals(100, p.earfcn)
        assertEquals(18_100, p.ulEarfcn)
        assertEquals(249, p.pci)
        assertEquals(-72.0, p.rsrp!!, 0.0)
        assertEquals(-4.0, p.rsrq!!, 0.0)
        assertEquals(-49.0, p.rssi!!, 0.0)
        assertEquals(37.0, p.sinr!!, 0.0)
        assertEquals(1, p.transmissionMode)
        assertEquals(1, report.rank)
        assertEquals(4321, report.tac)
        // `LTE TP ALL DL:0Mbps,UL:0Mbps`: the RB row is the last grant's.
        assertNull(report.rbDl)
        assertNull(report.rbUl)
        assertTrue("LTE Tx=3 dBm" in r.fields)
        // `CA:ADDED`: the three SCells are configured, not serving; S1 has an uplink.
        assertEquals(listOf(false, false, false), report.secondaries.values.map { it.active })
        assertEquals(listOf(true, null, null), report.secondaries.values.map { it.ulConfigured })
        assertTrue("CA=ADDED" in r.fields)
        assertTrue("S2=configured" in r.fields)

        val activated = read(ServiceModeScreens.E_LTE_CA.map { if (it.startsWith("CA:")) "CA:ACTIVATED, SC_NUM:3" else it }).report!!
        assertEquals(setOf(1, 2, 3), activated.secondaries.keys)
        val s2 = activated.secondaries.getValue(2)
        assertEquals(3, s2.band)
        assertEquals(1800, s2.earfcn)
        assertEquals(249, s2.pci)
        assertEquals(-71.0, s2.rsrp!!, 0.0)
        assertEquals(32.0, s2.sinr!!, 0.0)
        assertNull(s2.transmissionMode)

        // With traffic both ways the RB row is read; without its own row, the RB is not taken from "Max RB".
        val sending = ServiceModeScreens.E_LTE_CA.map { if (it.startsWith("LTE TP ALL")) "LTE TP ALL DL:3Mbps,UL:5Mbps" else it }
        assertEquals(0.0, read(sending).report!!.rbDl!!, 0.0)
        assertEquals(36.0, read(sending).report!!.rbUl!!, 0.0)
        val noRb = read(sending.filterNot { it.startsWith("RB(DL/UL)") }).report!!
        assertNull(noRb.rbDl)
        assertNull(noRb.rbUl)
    }

    @Test
    fun exynosConfiguredScellsAreNotActivated() {
        val r = read(ServiceModeScreens.E_LTE_CA_CONFIGURED)
        val report = r.report!!
        val p = report.primary!!
        assertEquals(39_248, p.earfcn)
        assertNull(p.ulEarfcn)
        assertTrue(report.secondaries.values.none { it.active })
        assertTrue("S1=configured" in r.fields && "S2=configured" in r.fields)

        // An `(Sn)ADD` row marks that SCell configured even on an ACTIVATED page; an active SCell without SINR keeps
        // its levels.
        val mixed = ServiceModeScreens.E_LTE_CA_CONFIGURED
            .map { if (it.startsWith("CA:")) "CA:ACTIVATED, SC_NUM:2" else it }
            .filterNot { it.startsWith("(S1)ADD") }
        val s1 = read(mixed).report!!.secondaries.values.single { it.active }
        assertEquals(39_050, s1.earfcn)
        assertEquals(251, s1.pci)
        assertEquals(-95.0, s1.rsrp!!, 0.0)
        assertEquals(-10.0, s1.rsrq!!, 0.0)
        assertNull(s1.sinr)
    }

    @Test
    fun exynosLteNsaKeepsLteAndNrPowerApart() {
        val r = read(ServiceModeScreens.E_LTE_NSA)
        assertTrue("LTE Tx=-24 dBm" in r.fields)
        assertTrue("NR Tx=21 dBm" in r.fields)
        val nr = r.report!!.nr!!
        assertEquals(78, nr.band)
        assertEquals(643_334, nr.arfcn)
        assertEquals(188, nr.pci)
        // `NR-CHBW` is not read as the carrier's width, only the BWP beside it.
        assertNull(nr.bandwidthKhz)
        assertEquals(1, nr.bwp)
        assertEquals(30, nr.scsKhz)
        assertEquals(3, nr.ssbIndex)
        // `NR RSRP`, not `NR-SSB RSRP`.
        assertEquals(listOf(-80.0, -12.0, -49.0), listOf(nr.rsrp, nr.rsrq, nr.rssi))
        assertNull(nr.sinr)
        assertNull(nr.puschDbm)
        assertNull(nr.pucchDbm)
        assertEquals(3, r.report!!.primary!!.transmissionMode)
    }

    @Test
    fun exynosNrSa() {
        val r = read(ServiceModeScreens.E_NR_SA)
        val report = r.report!!
        assertEquals("432", report.mcc)
        assertEquals("35", report.mnc)
        val nr = report.nr!!
        assertEquals(78, nr.band)
        assertEquals(643_296, nr.arfcn)
        assertEquals(307, nr.pci)
        assertNull(nr.bandwidthKhz)
        assertEquals(30, nr.scsKhz)
        assertEquals(1, nr.ssbIndex)
        assertEquals(listOf(-70.0, -10.0, -40.0), listOf(nr.rsrp, nr.rsrq, nr.rssi))
        assertNull(nr.sinr)
        assertEquals("CONNECTED", nr.rrcState)
        assertTrue("NR Tx=-6 dBm" in r.fields)
    }

    @Test
    fun exynosNrSaWithBandAndSsbChannelOnTwoRows() {
        val r = read(ServiceModeScreens.E_NR_SA_SPLIT)
        assertEquals(ServiceModeKind.EXYNOS_NR, r.kind)
        val nr = r.report!!.nr!!
        assertEquals(78, nr.band)
        assertEquals(643_296, nr.arfcn)
        assertEquals(307, nr.pci)
        assertEquals(2, nr.ssbIndex)
        assertEquals(-73.0, nr.rsrp!!, 0.0)
        assertEquals(30, nr.scsKhz)
        assertNull(nr.bandwidthKhz)
        assertTrue("NR Tx=16 dBm" in r.fields)
        // Without the SSB row the band alone gives nothing.
        assertNull(read(ServiceModeScreens.E_NR_SA_SPLIT.filterNot { it.startsWith("ARFCN") }).report)
    }

    @Test
    fun exynosGsmIdleHasNoTimingAdvance() {
        val report = read(ServiceModeScreens.E_GSM).report!!
        assertEquals("432", report.mcc)
        assertEquals("11", report.mnc)
        val g = report.gsm!!
        assertEquals(750, g.arfcn)
        assertEquals(1800, g.bandMhz)
        assertEquals(-102.0, g.rssiDbm!!, 0.0)
        assertNull(g.timingAdvance)
        assertNull(g.txDbm)
        // A dedicated channel's first screen still has the idle 0.
        val dedicated = ServiceModeScreens.E_GSM.map { if (it.startsWith("TCH Rx Lvl")) "TCH Rx Lvl:-92, Rx Q:6" else it }
        assertNull(read(dedicated).report!!.gsm!!.timingAdvance)
        assertEquals(3, read(dedicated.map { if (it.startsWith("Timing Advance")) "Timing Advance : 3" else it }).report!!.gsm!!.timingAdvance)
    }

    @Test
    fun exynosGsmTransferHasAdvanceAndPower() {
        fun page(ta: Int, tx: Int) = read(
            ServiceModeScreens.E_GSM_PGSM.map {
                when {
                    it.startsWith("Timing Advance") -> "Timing Advance : $ta"
                    it.startsWith("Tx_Pwr_Lvl") -> "Tx_Pwr_Lvl: $tx"
                    else -> it
                }
            },
        ).report!!
        // A transfer as its screens follow: idle, the advance first, then with the power, idle again.
        val seen = listOf(page(0, 0), page(2, 0), page(2, 33), page(0, 0)).map { it.gsm!!.timingAdvance to it.gsm!!.txDbm }
        assertEquals(listOf(null to null, 2 to null, 2 to 33, null to null), seen)
        // Next to the mast the advance is a real 0.
        assertEquals(0 to 33, page(0, 33).gsm!!.let { it.timingAdvance to it.txDbm })
        val sim = SimRadio(2, 1, "Test", NetworkMode.GSM, listOf(RadioCell(Rat.GSM, CellRole.PRIMARY, mcc = "520", mnc = "05", arfcn = 22)))
        val merged = page(2, 33).mergeInto(readingOf(sim)).reading.snapshot.sims.single()
        assertEquals(2 to 33, merged.diag!!.gsm!!.let { it.timingAdvance to it.txDbm })
        // The graph takes the power from there.
        assertEquals(33.0, com.efira.app.modem.sampleOf(1_000L, merged)!!.pusch!!, 0.0)
        assertNull(page(0, 0).mergeInto(readingOf(sim)).reading.snapshot.sims.single().diag)
    }

    @Test
    fun mediatekNrSaAndLteNsa() {
        val sa = read(ServiceModeScreens.M_NR_SA).report!!
        assertEquals(0, sa.simSlot)
        assertEquals("262", sa.mcc)
        val nr = sa.nr!!
        assertEquals(3, nr.band)
        assertEquals(375_390, nr.arfcn)
        assertEquals(229, nr.pci)
        assertEquals(15, nr.scsKhz)
        // `NR CHBW` is the active BWP's width, not the carrier's.
        assertNull(nr.bandwidthKhz)
        assertEquals(1, nr.bwp)
        assertEquals(3, nr.ssbIndex)
        assertEquals(-102.0, nr.rsrp!!, 0.0)
        assertEquals(-10.0, nr.rsrq!!, 0.0)
        assertNull(nr.sinr)
        assertNull(nr.puschDbm)
        assertNull(nr.pucchDbm)
        assertEquals(2, nr.ri)
        assertEquals(9, nr.cqi)

        val lte = read(ServiceModeScreens.M_LTE_NSA).report!!
        val p = lte.primary!!
        assertEquals(3, p.band)
        assertEquals(20_000, p.bandwidthKhz)
        assertEquals(1300, p.earfcn)
        assertEquals(293, p.pci)
        assertEquals(-104.0, p.rsrp!!, 0.0)
        assertEquals(-9.0, p.rsrq!!, 0.0)
        assertEquals(15.0, p.sinr!!, 0.0)
        assertEquals(2, lte.rank)
        assertNull(lte.dlModulation)
        assertEquals("QPSK", lte.ulModulation)
        val leg = lte.nr!!
        assertEquals(28, leg.band)
        assertEquals(156_510, leg.arfcn)
        assertEquals(20, leg.pci)
        assertEquals(15, leg.scsKhz)
        assertNull(leg.bandwidthKhz)
        assertEquals(0, leg.ssbIndex)
        assertEquals(-100.0, leg.rsrp!!, 0.0)
        assertEquals(-13.0, leg.rsrq!!, 0.0)
    }

    @Test
    fun mediatekIdleBwpWidthIsNotTheCarriers() {
        // The same 25 MHz cell in idle: the initial BWP's 10 MHz.
        val idle = ServiceModeScreens.M_NR_SA.map {
            when {
                it.startsWith("NR RRC") -> "NR RRC: IDLE"
                it.startsWith("NR CHBW") -> "NR CHBW: 10, BWP ID: 0"
                else -> it
            }
        }
        val r = read(idle)
        assertNull(r.report!!.nr!!.bandwidthKhz)
        assertTrue(r.fields.none { it.startsWith("NR width") })
        assertEquals(0, r.report!!.nr!!.bwp)
    }

    @Test
    fun layoutsNotReadGiveNoReport() {
        assertNull(read(ServiceModeScreens.OLD_GSM).report)
        assertNull(read(ServiceModeScreens.S_MAIN_MENU).report)
        val wcdma = listOf("DEBUG INFO : 0 0 3 44 0", "HPLMN(234-10) sim_state(1)", "Slot 1 with DDS", "Serving PLMN(234-10) - WCDMA", "RSCP: -80")
        val r = read(wcdma)
        assertEquals(ServiceModeKind.SNAPDRAGON_OTHER, r.kind)
        assertNull(r.report)
        // A screen of free text with familiar words.
        assertNull(read(listOf("UMTS : HOME", "PSC: 12, RSCP: -80, EcIo: -6", "BLER: 2")).report)
    }

    @Test
    fun bandOnlyWhenNamedOrWhenOneBandHoldsTheChannel() {
        val noBand = ServiceModeScreens.S26_NR_SA.filterNot { it.startsWith("NR_BAND") }
        assertEquals(3, read(noBand).report!!.nr!!.band)
        val n77or78 = noBand.map { if (it.startsWith("NR_ARFCN")) "NR_ARFCN: 650000" else it }
        assertNull(read(n77or78).report!!.nr!!.band)
    }

    // ── Merge ───────────────────────────────────────────────────────────────

    private fun nrSaSim(slot: Int, pci: Int = 586, arfcn: Int = 372_750, mcc: String = "262", mnc: String = "02") = SimRadio(
        subscriptionId = slot + 1,
        slot = slot,
        carrier = "Test",
        mode = NetworkMode.NR_SA,
        cells = listOf(RadioCell(Rat.NR, CellRole.PRIMARY, mcc = mcc, mnc = mnc, pci = pci, arfcn = arfcn, band = 3, rsrp = -86.0)),
    )

    private fun readingOf(vararg sims: SimRadio) =
        Reading.Cells(RadioSnapshot(SourceKind.SHIZUKU, takenAt = at, sims = sims.toList()))

    @Test
    fun s26PageMergesIntoTheMatchingSimAsTheRecordedReadingShowed() {
        val report = read(ServiceModeScreens.S26_NR_SA).report!!
        val merge = report.mergeInto(readingOf(nrSaSim(1)))
        assertEquals(1, merge.slot)
        assertNull(merge.reason)
        val sim = merge.reading.snapshot.sims.single()
        val cell = sim.primary!!
        assertEquals(-88.0, cell.rsrp!!, 0.0)
        assertEquals(-11.0, cell.rsrq!!, 0.0)
        assertEquals(19.0, cell.sinr!!, 0.0)
        assertEquals(25_000, cell.bandwidthKhz)
        assertEquals(3, cell.beam)
        val nr = sim.diag!!.nr.single()
        assertEquals(372_750L, nr.arfcn)
        assertNull(nr.dlArfcn)
        assertEquals(3, nr.band)
        assertEquals(25, nr.bandwidthMhz)
        assertEquals(15, nr.scsKhz)
        assertEquals(3, nr.ssb)
        assertNull(nr.bler)
        assertNull(nr.ulPower)
        assertNull(nr.ulPucch)
        assertEquals("CONNECTED", sim.diag!!.nrRrcState)
        assertFalse(sim.diag!!.ratesMeasured)
        val json = JSONObject(merge.reading.stats.getValue(1))
        assertEquals(1, json.optInt("no_rates"))
    }

    @Test
    fun nrSaConfiguredScellIsListedWithoutLevelsAndItsUplinkChannelOnlyAsUplink() {
        val r = read(ServiceModeScreens.S26_NR_SA_CA)
        val report = r.report!!
        assertEquals(
            listOf(ServiceModeNrScc(id = 1, active = false, arfcn = 156_510, pci = 395, band = 28, bandwidthKhz = 10_000, ulArfcn = 145_600)),
            report.nrSecondaries,
        )
        assertTrue("NR S1=configured" in r.fields)
        assertTrue(r.unmatched.none { it.startsWith("NR SA") || it.startsWith("BAND") || it.startsWith("NRARFCN") })
        // The PCell's own figures are untouched by the blocks below it.
        assertEquals(372_750, report.nr!!.arfcn)
        assertEquals(211, report.nr!!.pci)

        val sim = report.mergeInto(readingOf(nrSaSim(1, pci = 211))).reading.snapshot.sims.single()
        // Configured only: a serving cell without levels.
        assertEquals(RadioCell(Rat.NR, CellRole.SECONDARY, pci = 395, arfcn = 156_510, band = 28, bandwidthKhz = 10_000), sim.secondary.single())
        val (pcell, s1) = sim.diag!!.nr
        assertEquals(2, sim.diag!!.nr.size)
        assertEquals(true, pcell.pcell)
        assertNull(pcell.uplinkArfcn)
        assertEquals(false, s1.pcell)
        assertEquals(1, s1.cc)
        assertEquals(156_510L, s1.arfcn)
        assertEquals(395, s1.pci)
        assertEquals(28, s1.band)
        assertEquals(10, s1.bandwidthMhz)
        assertNull(s1.rsrp)
        assertNull(s1.rsrq)
        assertNull(s1.sinr)
        // The uplink channel shows where uplink channels do, never as the downlink's.
        assertEquals(145_600L, s1.uplinkArfcn)
        assertTrue(s1.goesUp)

        // Through the readings' JSON as it is stored.
        val back = DiagStats.parse(JSONObject(sim.diag!!.toJson().toString())).nr
        assertEquals(listOf(null, 145_600L), back.map { it.ulArfcn })
        assertEquals(listOf(null, true), back.map { it.ulConfigured })
    }

    @Test
    fun nrSaScellBlocksOfOlderPages() {
        // Two configured SCells, no uplink block: listed, no levels, no uplink.
        val add = read(ServiceModeScreens.S_NR_SA_ADD).report!!
        assertEquals(listOf(1 to false, 2 to false), add.nrSecondaries.map { it.id to it.active })
        assertEquals(listOf(41 to 40_000, 25 to 10_000), add.nrSecondaries.map { it.band to it.bandwidthKhz })
        assertEquals(listOf(507_870 to 307, 389_090 to 844), add.nrSecondaries.map { it.arfcn to it.pci })
        val addSim = add.mergeInto(readingOf(nrSaSim(0, pci = 77, arfcn = 520_110, mcc = "310", mnc = "260"))).reading.snapshot.sims.single()
        assertEquals(listOf(507_870 to 307, 389_090 to 844), addSim.secondary.map { it.arfcn to it.pci })
        assertEquals(3, addSim.diag!!.nr.size)
        assertTrue(addSim.diag!!.nr.drop(1).none { it.goesUp || it.rsrp != null })

        // Activated SCells with levels; the uplink block (ID 1) is the downlink's ID 2 by PCI and band.
        val act = read(ServiceModeScreens.S_NR_SA_ACT_UL).report!!
        assertEquals(
            listOf(
                ServiceModeNrScc(1, true, 638_976, 42, 78, 60_000, -108.0, -14.0),
                ServiceModeNrScc(2, true, 527_070, 835, 7, 20_000, -114.0, -15.0, ulArfcn = 504_000),
            ),
            act.nrSecondaries,
        )
        val actSim = act.mergeInto(readingOf(nrSaSim(0, pci = 958, arfcn = 176_890, mcc = "520", mnc = "03"))).reading.snapshot.sims.single()
        assertEquals(NetworkMode.NR_SA, actSim.mode)
        val scells = actSim.secondary
        assertEquals(listOf(42 to -108.0, 835 to -114.0), scells.map { it.pci to it.rsrp })
        assertTrue(scells.all { it.role == CellRole.SECONDARY && it.rat == Rat.NR })
        assertEquals(listOf(null, null, 504_000L), actSim.diag!!.nr.map { it.ulArfcn })

        // An activated SCell printing the fillers: active, no levels.
        val filler = ServiceModeScreens.S_NR_SA_N41.map { if (it.startsWith("RSRP : -96")) "RSRP : -140  RSRQ: -43" else it }
        val f = read(filler).report!!.nrSecondaries.single()
        assertEquals(true, f.active)
        assertNull(f.rsrp)
        assertNull(f.rsrq)
        assertEquals(511_710 to 15, f.arfcn to f.pci)
    }

    @Test
    fun namedSlotOnlyWithItsCellAndNeverTwoSims() {
        val report = read(ServiceModeScreens.S26_NR_SA).report!!
        // Slot 2 and two SIMs: only the SIM at index 1 is touched.
        val two = report.mergeInto(readingOf(nrSaSim(0, pci = 586), nrSaSim(1)))
        assertEquals(1, two.slot)
        assertNull(two.reading.snapshot.sims[0].diag)
        assertNotNull(two.reading.snapshot.sims[1].diag)

        // "Slot 2 with DDS" while only the SIM at index 0 has the screen's cell: merged nowhere.
        val other = report.mergeInto(readingOf(nrSaSim(0), nrSaSim(1, pci = 12)))
        assertNull(other.slot)
        assertEquals("SIM 2's cell differs", other.reason)

        // An Exynos page names no slot: a cell both SIMs have is merged into neither.
        val lte = read(ServiceModeScreens.E_LTE_CA.map { if (it.startsWith("CA:")) "CA:ACTIVATED, SC_NUM:3" else it }).report!!
        fun lteSim(slot: Int) = SimRadio(
            slot + 1, slot, "Test", NetworkMode.LTE,
            listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "432", mnc = "35", pci = 249, arfcn = 100)),
        )
        val both = lte.mergeInto(readingOf(lteSim(0), lteSim(1)))
        assertNull(both.slot)
        assertEquals("two SIMs match", both.reason)
        val one = lte.mergeInto(readingOf(lteSim(0)))
        assertEquals(0, one.slot)
        val sim = one.reading.snapshot.sims.single()
        assertEquals(NetworkMode.LTE_CA, sim.mode)
        assertEquals(3, sim.secondary.size)
        val pcell = sim.diag!!.carriers.first { it.slot == 0 }
        // The LTE power names no channel: not shown as PUSCH.
        assertNull(pcell.ulPower)
        assertEquals(1, pcell.rank)
        // No traffic on the page: no RBs.
        assertNull(pcell.rbs)
    }

    @Test
    fun twoSimsOnOneCellAreToldByTheRowTheMenuWasOpenedOn() {
        // Two SIMs of one network on one cell; the Exynos page names no SIM.
        val report = read(ServiceModeScreens.E_LTE_ENDC_LOADED).report!!
        val first = lteSim(446, 1275, "520", "04")
        val both = readingOf(first, first.copy(subscriptionId = 2, slot = 1))
        assertEquals("two SIMs match", report.mergeInto(both).reason)
        assertEquals(1, report.mergeInto(both, opened = 1).slot)
        assertEquals(0, report.mergeInto(both, opened = 0).slot)
        // Not a reason to give a SIM the figures of a cell it is not on.
        val apart = readingOf(first, lteSim(12, 1275, "520", "04").copy(subscriptionId = 2, slot = 1))
        assertEquals(0, report.mergeInto(apart, opened = 1).slot)
    }

    @Test
    fun nsaLegAndGsmMerge() {
        val nsa = read(ServiceModeScreens.S_LTE_NSA).report!!
        val sim = SimRadio(
            2, 1, "Test", NetworkMode.LTE,
            listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "420", mnc = "04", pci = 144, arfcn = 1650)),
        )
        val merged = nsa.mergeInto(readingOf(sim)).reading.snapshot.sims.single()
        assertEquals(NetworkMode.NR_NSA, merged.mode)
        val leg = merged.secondary.single { it.rat == Rat.NR }
        assertEquals(511, leg.pci)
        assertEquals(528_996, leg.arfcn)
        assertEquals(41, leg.band)
        val nr = merged.diag!!.nr.single()
        assertEquals(23.0, nr.ulPucch!!, 0.0)
        assertNull(nr.ulPower)

        val gsm = read(ServiceModeScreens.S_GSM_1800).report!!
        val gsmSim = SimRadio(2, 1, "Test", NetworkMode.GSM, listOf(RadioCell(Rat.GSM, CellRole.PRIMARY, mcc = "505", mnc = "13", arfcn = 848)))
        val g = gsm.mergeInto(readingOf(gsmSim))
        assertEquals(1, g.slot)
        assertEquals(-81.0, g.reading.snapshot.sims.single().primary!!.rssi!!, 0.0)
        // Nothing for diagnostics on an idle page.
        assertNull(g.reading.snapshot.sims.single().diag)
    }

    @Test
    fun exynosUplinkOnlyWhenItPairsWithTheDownlink() {
        // Rows end at 31 characters: after a 5-digit downlink the uplink loses its last digits.
        fun ul(row: String, band: Int = 1) = read(
            ServiceModeScreens.E_LTE_CA.map {
                when {
                    it.startsWith("DL & UL") -> row
                    it.startsWith("Band:") -> "Band:$band BW: 20MHz"
                    else -> it
                }
            },
        ).report!!.primary!!
        val b66cut = ul("DL & UL Frequency: 67036 / 1325", band = 66)
        assertEquals(67_036, b66cut.earfcn)
        assertEquals(66, b66cut.band)
        assertNull(b66cut.ulEarfcn)
        assertNull(ul("DL & UL Frequency: 39348 / 3934", band = 40).ulEarfcn)
        // Whole rows: B66 pairs 67036 with 132572 (both 600 channels into the band), TDD B40 with itself.
        assertEquals(132_572, ul("DL & UL Frequency: 67036 / 132572", band = 66).ulEarfcn)
        assertEquals(39_348, ul("DL & UL Frequency: 39348 / 39348", band = 40).ulEarfcn)
        assertEquals(21_599, read(ServiceModeScreens.E_LTE_SHORT_CELL).report!!.primary!!.ulEarfcn)
        // An uplink of another band, or of a band without one (B29), is not this carrier's.
        assertNull(ul("DL & UL Frequency: 100 / 18101").ulEarfcn)
        assertNull(ul("DL & UL Frequency: 9700 / 27700", band = 29).ulEarfcn)
    }

    @Test
    fun exynosLteShortCellRowIsReadWithoutItsNumber() {
        val r = read(ServiceModeScreens.E_LTE_SHORT_CELL)
        assertEquals(ServiceModeKind.EXYNOS_LTE, r.kind)
        val report = r.report!!
        assertNull(report.cellId)
        assertEquals("432", report.mcc)
        val p = report.primary!!
        assertEquals(8, p.band)
        assertEquals(3_000, p.bandwidthKhz)
        assertEquals(3599, p.earfcn)
        assertEquals(74, p.pci)
        assertEquals(-97.0, p.rsrp!!, 0.0)
        assertEquals(-12.0, p.rsrq!!, 0.0)
        assertEquals(-80.0, p.rssi!!, 0.0)
        assertEquals(0.0, p.sinr!!, 0.0)
        assertEquals(1, report.rank)
        assertEquals(4321, report.tac)
        // No rate row on this layout: the RB row may be the last grant's.
        assertNull(report.rbDl)
        assertNull(report.rbUl)
        assertTrue("RB(DL/UL):0/5" in r.unmatched)
        assertTrue("LTE Tx=21 dBm" in r.fields)

        // The same layout from its `Band` row on, with an SCell: told by the serving-cell row.
        val ca = read(ServiceModeScreens.E_LTE_SHORT_CELL_CA)
        assertEquals(ServiceModeKind.EXYNOS_LTE, ca.kind)
        val caReport = ca.report!!
        val caPcell = caReport.primary!!
        assertEquals(283, caPcell.pci)
        assertEquals(1275, caPcell.earfcn)
        assertEquals(19_275, caPcell.ulEarfcn)
        assertEquals(4, caPcell.transmissionMode)
        val s1 = caReport.secondaries.getValue(1)
        assertEquals(7, s1.band)
        assertEquals(3400, s1.earfcn)
        assertEquals(-110.0, s1.rsrp!!, 0.0)

        // Matched by channel and PCI, as the row's number is no cell identity.
        val sim = SimRadio(
            1, 0, "Test", NetworkMode.LTE,
            listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "432", mnc = "35", pci = 74, arfcn = 3599, cellId = 123_456_789L)),
        )
        val merge = report.mergeInto(readingOf(sim))
        assertEquals(0, merge.slot)
        val cell = merge.reading.snapshot.sims.single().primary!!
        assertEquals(123_456_789L, cell.cellId)
        assertEquals(-80.0, cell.rssi!!, 0.0)
        assertNull(report.mergeInto(readingOf(sim.copy(cells = listOf(sim.cells.single().copy(pci = 75))))).slot)
    }

    @Test
    fun snapdragonScellRowsWithTheirPrefixAndCutSnr() {
        val report = read(ServiceModeScreens.S_LTE_CA_PREFIXED).report!!
        val p = report.primary!!
        assertEquals(2, p.band)
        assertEquals(15_000, p.bandwidthKhz)
        assertEquals(675, p.earfcn)
        assertEquals(5.0, p.sinr!!, 0.0)
        val s1 = report.secondaries.getValue(1)
        assertEquals(12, s1.band)
        assertEquals(10_000, s1.bandwidthKhz)
        assertEquals(5110, s1.earfcn)
        assertEquals(371, s1.pci)
        assertEquals(-102.0, s1.rsrp!!, 0.0)
        assertEquals(-12.0, s1.rsrq!!, 0.0)
        // "SNR:14." lost its decimal at the row's end: no SNR rather than 14.
        assertNull(s1.sinr)
        assertEquals(1025, report.secondaries.getValue(2).earfcn)
    }

    @Test
    fun aFilledOneRowNrLevelsLineIsNotRead() {
        // 33 characters filled: the screen shows "-1" for an RSRQ of -11.
        val cut = ServiceModeScreens.S_LTE_CA.map { if (it.startsWith("NR-RSRP")) "NR-RSRP: -93 SINR: 5.0 RSRQ: -1" else it }
        val r = read(cut)
        assertNull(r.report!!.nr)
        assertTrue("NR-RSRP: -93 SINR: 5.0 RSRQ: -1" in r.unmatched)
    }

    @Test
    fun ssbSpacingMustBeOneOfTheBands() {
        // n78 has only 30 kHz; n3 only 15; n41 both (TS 38.101-1 table 5.4.3.3-1).
        fun scs(page: List<String>, spacing: String) = read(page.map { if (it.startsWith("NR_SCS")) "NR_SCS: $spacing" else it }).report!!.nr!!.scsKhz
        val n78 = ServiceModeScreens.S_NR_SA_NRDC
        assertNull(scs(n78, "15kHz"))
        assertEquals(30, scs(n78, "30kHz"))
        assertNull(scs(ServiceModeScreens.S26_NR_SA, "30kHz"))
        assertEquals(15, scs(ServiceModeScreens.S26_NR_SA, "15kHz"))
        assertEquals(15, scs(ServiceModeScreens.S_NR_SA_N41, "15kHz"))
        assertEquals(30, scs(ServiceModeScreens.S_NR_SA_N41, "30kHz"))
    }

    @Test
    fun gsmBandsOfEveryNaming() {
        val pcs = read(ServiceModeScreens.S_GSM_1900).report!!.gsm!!
        assertEquals(1900, pcs.bandMhz)
        assertEquals(583, pcs.arfcn)
        assertEquals(-71.0, pcs.rssiDbm!!, 0.0)
        val pgsm = read(ServiceModeScreens.E_GSM_PGSM).report!!.gsm!!
        assertEquals(900, pgsm.bandMhz)
        assertEquals(22, pgsm.arfcn)
        assertEquals(-98.0, pgsm.rssiDbm!!, 0.0)
        // Transmitting: the advance is of now.
        assertEquals(18, pgsm.timingAdvance)
        assertEquals(33, pgsm.txDbm)
    }

    // ── Scheduling rows: read only where the page proves them ───────────────────────────────────────────────────

    private fun lteSim(pci: Int, earfcn: Int, mcc: String, mnc: String) = SimRadio(
        1, 0, "Test", NetworkMode.LTE,
        listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = mcc, mnc = mnc, pci = pci, arfcn = earfcn)),
    )

    private fun diagOf(rows: List<String>, sim: SimRadio) =
        read(rows).report!!.mergeInto(readingOf(sim)).reading.snapshot.sims.single()

    @Test
    fun exynosLteGrantsWhileDownloading() {
        val sim = diagOf(ServiceModeScreens.E_LTE_ENDC_LOADED, lteSim(446, 1275, "520", "04"))
        val pcell = sim.diag!!.carriers.first { it.slot == 0 }
        // `DL MCS1:4` / `DL MCS2:0`: modulation orders, codeword 0 16QAM and none on the second at rank 1.
        assertEquals(listOf("16QAM", null), pcell.cwModulation)
        assertEquals("16QAM", pcell.modulation)
        assertNull(pcell.mcs)
        assertEquals(63.0, pcell.rbs!!, 0.0)
        // `UL:0Mbps`: the UL rows are the last grant's, not this second's.
        assertNull(pcell.ulModulation)
        assertNull(pcell.ulRbs)
        assertEquals(1, pcell.rank)
        // Both SCells activated, neither sends (`ULCA:NONE`).
        val scells = sim.diag!!.carriers.filter { it.slot > 0 }
        assertEquals(listOf(2, 2), scells.map { it.state })
        assertEquals(listOf(false, false), scells.map { it.ulConfigured })
        assertEquals(2, sim.secondary.count { it.rat == Rat.LTE })

        // The NR leg: CQI 10, rank 3 (RI 2), the last grants both ways (NR DL 203 Mbps, UL 1 Mbps), 2 layers.
        val nr = sim.diag!!.nr.single()
        assertEquals(10, nr.cqi)
        assertEquals(3, nr.ri)
        assertEquals(18.0, nr.mcs!!, 0.0)
        assertEquals(23.0, nr.ulMcs!!, 0.0)
        assertEquals(2.0, nr.layers!!, 0.0)
        assertNull(nr.modulation)
        assertNull(nr.bler)
        assertNull(nr.sinr)
        assertFalse(sim.diag!!.ratesMeasured)
        assertTrue(read(ServiceModeScreens.E_LTE_ENDC_LOADED).unmatched.none { it.startsWith("MCS DL/UL") || it.startsWith("DL MCS1") })
    }

    @Test
    fun exynosGrantRowsAtRestAreNotRead() {
        val r = read(ServiceModeScreens.E_LTE_ENDC_ADDED)
        val sim = r.report!!.mergeInto(readingOf(lteSim(50, 1800, "432", "35"))).reading.snapshot.sims.single()
        val pcell = sim.diag!!.carriers.first { it.slot == 0 }
        // `LTE TP ALL DL:0Mbps,UL:0Mbps`: `UL MCS1:6` and `RB(DL/UL):0/2` are the last grant's.
        assertNull(pcell.cwModulation)
        assertNull(pcell.ulModulation)
        assertNull(pcell.rbs)
        assertNull(pcell.ulRbs)
        assertTrue("UL MCS1:6" in r.unmatched && "RB(DL/UL):0/2" in r.unmatched)
        // The NR leg reports CQI 15 and rank 1 while connected; its grant rows show no traffic.
        val nr = sim.diag!!.nr.single()
        assertEquals(15, nr.cqi)
        assertEquals(1, nr.ri)
        assertNull(nr.mcs)
        assertNull(nr.ulMcs)
        assertNull(nr.modulation)
        assertNull(nr.layers)
        assertNull(nr.ulLayers)
        // Idle, or EN-DC inactive: no channel report.
        for (page in listOf(
            ServiceModeScreens.E_LTE_ENDC_ADDED.map { if (it.startsWith("RRC:")) "RRC: IDLE" else it },
            ServiceModeScreens.E_LTE_ENDC_ADDED.map { if (it.startsWith("ENDC Status")) "ENDC Status: Inactive" else it },
        )) {
            val leg = page.let { diagOf(it, lteSim(50, 1800, "432", "35")).diag!!.nr.single() }
            assertNull(leg.cqi)
            assertNull(leg.ri)
        }
        // All three zero: no report.
        val zero = ServiceModeScreens.E_LTE_ENDC_ADDED.map { if (it.startsWith("NR SINR")) "NR SINR: 0, RI: 0, CQI: 0" else it }
        assertNull(diagOf(zero, lteSim(50, 1800, "432", "35")).diag!!.nr.single().cqi)
    }

    @Test
    fun exynosConfiguredLteScellsAreListedAsConfigured() {
        val sim = diagOf(ServiceModeScreens.E_LTE_ENDC_ADDED, lteSim(50, 1800, "432", "35"))
        val scells = sim.diag!!.carriers.filter { it.slot > 0 }
        assertEquals(listOf(1, 1), scells.map { it.state })
        assertEquals(listOf(2850L, 3048L), scells.map { it.earfcn })
        assertEquals(listOf(-81.0, -84.0), scells.map { it.rsrp })
        assertEquals(listOf<Double?>(null, null), scells.map { it.sinr })
        assertEquals(listOf(false, false), scells.map { it.ulConfigured })
        assertEquals(listOf(2850, 3048), sim.secondary.filter { it.rat == Rat.LTE }.map { it.arfcn })
        assertEquals(NetworkMode.NR_NSA, sim.mode)
    }

    @Test
    fun exynosNrSaChannelReportAndScells() {
        val r = read(ServiceModeScreens.E_NR_SA_CA)
        val sim = r.report!!.mergeInto(readingOf(nrSaSim(0, pci = 47, arfcn = 628_800))).reading.snapshot.sims.single()
        val nr = sim.diag!!.nr
        val pcell = nr.single { it.pcell == true }
        assertEquals(15, pcell.cqi)
        assertEquals(1, pcell.ri)
        // `TP DL: 0Mbps`, `TP UL: 0Mbps`: the grant rows are not this second's.
        assertNull(pcell.mcs)
        assertNull(pcell.ulMcs)
        assertNull(pcell.layers)
        // `<NR CA Information>`: two configured SCells by their SSB channel, the second with an uplink SCell.
        val s = nr.filter { it.pcell == false }
        assertEquals(listOf(2, 1), s.map { it.cc })
        assertEquals(listOf(156_510L, 372_750L), s.map { it.arfcn })
        assertEquals(listOf(649, 905), s.map { it.pci })
        assertEquals(listOf(28, 3), s.map { it.band })
        assertEquals(listOf(10, 20), s.map { it.bandwidthMhz })
        assertEquals(listOf(-94.0 to -14.0, -93.0 to -12.0), s.map { it.rsrp to it.rsrq })
        assertEquals(listOf(false, true), s.map { it.ulConfigured })
        // Its uplink rows name another PCI: the channel is not taken.
        assertEquals(listOf<Long?>(null, null), s.map { it.ulArfcn })
        assertEquals(listOf(156_510, 372_750), sim.secondary.map { it.arfcn })
        // Activated: the same.
        val activated = ServiceModeScreens.E_NR_SA_CA.map { if (it == "[S1]SCellStatus: Deactivated") "[S1]SCellStatus: Activated" else it }
        val withScell = diagOf(activated, nrSaSim(0, pci = 47, arfcn = 628_800))
        assertEquals(listOf(156_510, 372_750), withScell.secondary.map { it.arfcn })
    }

    @Test
    fun blerAndDrxOnlyWhereTheirUnitsAreKnown() {
        fun page(vararg changes: Pair<String, String>) = ServiceModeScreens.E_NR_SA_N3_N78.map { row -> changes.firstOrNull { row.startsWith(it.first) }?.second ?: row }
        fun diag(rows: List<String>, model: String = "SM-S926B") =
            ServiceModeParser.read(ServiceModeScreen(at, rows), ServiceModeParser.printsKnownUnits(model)).report!!.mergeInto(readingOf(nrSaSim(0, pci = 242))).reading.snapshot.sims.single().diag!!
        val told = diag(page())
        assertEquals(listOf(2, null), told.nr.map { it.blerTens })
        assertNull(told.nr[0].bler)
        assertEquals(DebugDrx(onDurationMs = 10.0), told.drx)
        // Kept with the reading.
        val kept = DiagStats.parse(JSONObject(told.toJson().toString()))
        assertEquals(told.nr, kept.nr)
        assertEquals(told.drx, kept.drx)
        for (model in listOf("SM-S901B", "SM-S721B", "SM-A546B", "")) {
            val other = diag(page(), model)
            assertNull(other.nr[0].blerTens)
            assertNull(other.drx)
        }
        for (model in listOf("SM-S921B", "SM-A556B", "SM-A356B")) assertEquals(2, diag(page(), model).nr[0].blerTens)
        // Without traffic, or a block's layers, the 0 is nobody's.
        assertNull(diag(page("TP DL" to "TP DL: 0Mbps")).nr[0].blerTens)
        assertNull(diag(page("numLayer" to "numLayer : 0, DL BLER: 0")).nr[0].blerTens)
        assertEquals(0, diag(page("numLayer" to "numLayer : 1, DL BLER: 0")).nr[0].blerTens)
        assertEquals(listOf("< 10 %", "20–29 %", "100 %", "0.4 %"), listOf(0, 2, 10).map { com.efira.app.ui.modem.blerText(told.nr[0].copy(blerTens = it)) } + com.efira.app.ui.modem.blerText(told.nr[0].copy(bler = 0.4)))
        // No DRX; one that may be 1/32 ms; a long one.
        fun on(row: String) = diag(page("CDRX" to row)).drx?.onDurationMs
        assertNull(on("CDRX ON Duration:0/Inactivity:0"))
        assertNull(on("CDRX OFF"))
        assertNull(on("CDRX ON Duration:20/Inactivity:"))
        assertEquals(40.0, on("CDRX ON Duration:40/Inactivity:")!!, 0.0)
        // Beside LTE.
        val nsa = ServiceModeParser.read(ServiceModeScreen(at, ServiceModeScreens.E_LTE_NSA_NR_CA.map { if (it.startsWith("numLayer")) "numLayer : 1, DL BLER: 1" else it }), true).report!!
        assertEquals(1, nsa.nr!!.blerTens)
    }

    @Test
    fun exynosNrSaPageUnderLoad() {
        val r = read(ServiceModeScreens.E_NR_SA_N3_N78)
        val sim = r.report!!.mergeInto(readingOf(nrSaSim(0, pci = 242))).reading.snapshot.sims.single()
        val cell = sim.primary!!
        // The serving levels, not the `SSB RSRP` row's; its SINR is no SS-SINR.
        assertEquals(listOf(-98.0, -13.0, -70.0, null), listOf(cell.rsrp, cell.rsrq, cell.rssi, cell.sinr))
        assertTrue("SSB RSRP:-94" in r.unmatched)
        val (pcell, s1) = sim.diag!!.nr
        assertEquals(1, pcell.bwp)
        assertEquals(listOf(11.0, 25.0, 7.0, 14.0), pcell.pdschSinrRx)
        assertEquals(2.0, pcell.layers!!, 0.0)
        // `Tx Pwr: 255`: none.
        assertNull(sim.diag!!.totals!!.nrTxPower)
        assertEquals(listOf(-122.0, -18.0), listOf(s1.rsrp, s1.rsrq))
        assertEquals(80, s1.bandwidthMhz)
        assertEquals(listOf(null, true), listOf(pcell.activated, s1.activated))
        val scell = sim.secondary.single()
        assertEquals(RadioCell(Rat.NR, CellRole.SECONDARY, pci = 183, arfcn = 628_800, band = 78, bandwidthKhz = 80_000, rsrp = -122.0, rsrq = -18.0), scell)
        // Kept with the reading.
        assertEquals(sim.diag!!.nr, DiagStats.parse(JSONObject(sim.diag!!.toJson().toString())).nr)

        // Two antennas in use; none without data in the second; the levels stay in idle.
        fun page(vararg changes: Pair<String, String>) = ServiceModeScreens.E_NR_SA_N3_N78.map { row -> changes.firstOrNull { row.startsWith(it.first) }?.second ?: row }
        fun pcell(vararg changes: Pair<String, String>) = diagOf(page(*changes), nrSaSim(0, pci = 242)).diag!!.nr.first()
        assertEquals(listOf(7.0, 7.0, null, null), pcell("PDSCH" to "PDSCH_SINR : 7/7/-30/-30").pdschSinrRx)
        val rest = pcell("TP DL" to "TP DL: 0Mbps", "RRC" to "RRC: IDLE", "CHBW" to "CHBW: 20, BWP: 0, CHUlBW: 20")
        assertNull(rest.pdschSinrRx)
        assertEquals(0, rest.bwp)
        assertEquals(-98.0, rest.rsrp!!, 0.0)
        // An SCell not measured.
        val unmeasured = diagOf(page("[S1]SecCellRsRsp" to "[S1]SecCellRsRsp: 0", "[S1]SecCellRsRsq" to "[S1]SecCellRsRsq: 0"), nrSaSim(0, pci = 242))
        assertEquals(listOf(null, null), unmeasured.secondary.single().let { listOf(it.rsrp, it.rsrq) })
    }

    @Test
    fun exynosNsaLegStandsOnce() {
        // Android has the leg's levels without its cell; the radio lists n3 by the middle of its carrier and n78 by its PCI alone.
        val carriers = listOf(
            ShellCarrier(true, Rat.LTE, 154, 100, 1, 20_000), ShellCarrier(false, Rat.LTE, 73, 2_850, 7, 20_000), ShellCarrier(false, Rat.LTE, 137, 6_300, 20, 10_000),
            ShellCarrier(false, Rat.NR, 242, 373_020, 3, 20_000), ShellCarrier(false, Rat.NR, 183, null, null, null),
        )
        val android = lteSim(154, 100, "262", "02").let { sim ->
            sim.copy(mode = NetworkMode.NR_NSA, cells = sim.cells + RadioCell(Rat.NR, CellRole.SECONDARY, rsrp = -97.0, rsrq = -12.0, sinr = 2.0))
        }.withCarriers(carriers)
        val read = read(ServiceModeScreens.E_LTE_NSA_NR_CA).report!!.mergeInto(readingOf(android)).reading.withNrChannels(mapOf(0 to carriers))
        val sim = read.snapshot.sims.single()
        val nr = sim.secondary.filter { it.rat == Rat.NR }
        assertEquals(listOf(372_750 to 242, 628_800 to 183), nr.map { it.arfcn to it.pci })
        assertEquals(listOf(20_000, 80_000), nr.map { it.bandwidthKhz })
        assertEquals(listOf(-98.0 to -13.0, -124.0 to -18.0), nr.map { it.rsrp to it.rsrq })
        assertEquals(2.0, nr[0].sinr!!, 0.0)
        assertEquals(listOf(2_850, 6_300), sim.secondary.filter { it.rat == Rat.LTE }.map { it.arfcn })
        val diag = sim.diag!!
        assertEquals(2, diag.nr.size)
        assertEquals(listOf(20, 80), diag.nr.map { it.bandwidthMhz })
        assertEquals(listOf(373_020L, null), diag.nr.map { it.dlArfcn })
        assertEquals(2.0, diag.nr[0].sinr!!, 0.0)
        assertEquals("Connected", diag.lteRrcState)
        assertEquals(listOf(372_750 to 814), sim.cells.filter { it.role == CellRole.NEIGHBOUR && it.rat == Rat.NR }.map { it.arfcn to it.pci })
        // Known by the page's channel already, and as a neighbour of Android's: still once.
        val twice = android.copy(cells = android.cells + RadioCell(Rat.NR, CellRole.NEIGHBOUR, pci = 242, arfcn = 372_750, rsrp = -99.0))
        val once = read(ServiceModeScreens.E_LTE_NSA_NR_CA).report!!.mergeInto(readingOf(twice)).reading.snapshot.sims.single()
        assertEquals(1, once.cells.count { it.rat == Rat.NR && it.pci == 242 })
    }

    @Test
    fun exynosNrCarrierChannelFromTheRadio() {
        val page = ServiceModeScreens.E_NR_SA_N3_N78
        fun carrier(arfcn: Int?, pci: Int = 242, primary: Boolean = true) = ShellCarrier(primary, Rat.NR, pci, arfcn, 3, 20_000)
        fun channel(vararg carriers: ShellCarrier, widthKhz: Int? = 20_000): Pair<Long?, Long?> {
            val android = nrSaSim(0, pci = 242).let { it.copy(cells = it.cells.map { cell -> cell.copy(bandwidthKhz = widthKhz) }) }
            val read = read(page).report!!.mergeInto(readingOf(android)).reading.withNrChannels(mapOf(0 to carriers.toList()))
            val nr = read.snapshot.sims.single().diag!!.nr
            assertEquals(nr, DiagStats.parse(JSONObject(read.stats.getValue(0))).nr)
            return nr.first().let { it.dlArfcn to it.uplinkArfcn }
        }
        assertEquals(373_020L to 354_020L, channel(carrier(373_020)))
        // The SSB's own number, another cell's, another carrier's, one outside the width, none.
        for (other in listOf(carrier(372_750), carrier(373_020, pci = 1), carrier(373_020, primary = false), carrier(375_000), carrier(null))) assertEquals(null to null, channel(other))
        assertEquals(null to null, channel())
        // The page has no width of its own: without Android's there is nothing to check the channel by.
        assertEquals(null to null, channel(carrier(373_020), widthKhz = null))
    }

    @Test
    fun lteRrcStateOfEveryLayout() {
        fun state(rows: List<String>, from: String = "", to: String = "") = read(rows.map { it.replace(from, to) }).report!!.lteRrcState
        assertEquals("Connected", state(ServiceModeScreens.S_LTE_CA))
        assertEquals("Idle", state(ServiceModeScreens.S_LTE_CA, "LTE RRC:CONN", "LTE RRC:IDLE"))
        assertNull(state(ServiceModeScreens.S_LTE_CA, "LTE RRC:CONN", "LTE RRC:--"))
        assertEquals("Connected", state(ServiceModeScreens.E_LTE_NSA))
        assertEquals("Idle", state(ServiceModeScreens.E_LTE_NSA, "RRC: CONNECTED", "RRC: IDLE"))
        // An NR page's own state stays the NR cell's.
        assertNull(read(ServiceModeScreens.E_NR_SA_N3_N78).report!!.lteRrcState)
    }

    @Test
    fun rrcStateFromTheRadioLog() {
        val log = SamsungRrcLog()
        fun line(rat: String, state: Int, phone: Int = 0) = "         1798234519.405  1878  1948 D SEM_RILJ: [UNSL]< UNSOL_OEM_RRC_STATE_CHANGED {.rat = $rat, .state = $state} [PHONE$phone]"
        val sim = nrSaSim(0, pci = 242)
        fun shown(of: SimRadio = sim) = log.apply(readingOf(of))
        assertSame(sim, shown().snapshot.sims.single())
        assertFalse(log.onLine("         1798234519.405  1878  1948 D SEM_RILJ: [UNSL]< UNSOL_OEM_EXECUTE [PHONE0]"))
        assertTrue(log.onLine(line("NR", 1)))
        assertEquals("CONNECTED", shown().snapshot.sims.single().diag!!.nrRrcState)
        assertTrue(shown().stats.getValue(0).contains("CONNECTED"))
        // Ahead of the menu's page, whose other figures stay.
        log.onLine(line("NR", 0))
        val page = diagOf(ServiceModeScreens.E_NR_SA_N3_N78, sim)
        val told = shown(page).snapshot.sims.single()
        assertEquals("IDLE", told.diag!!.nrRrcState)
        assertEquals(page.diag!!.nr, told.diag!!.nr)
        // Another SIM's, another technology's: not this cell's.
        log.onLine(line("NR", 1, phone = 1))
        assertEquals("IDLE", shown().snapshot.sims.single().diag!!.nrRrcState)
        log.onLine(line("LTE", 1))
        assertSame(sim, shown().snapshot.sims.single())
        assertEquals("Connected", shown(lteSim(242, 1_300, "262", "02")).snapshot.sims.single().diag!!.lteRrcState)
        log.clear()
        assertFalse(log.known)
    }

    @Test
    fun callFromTheImsLog() {
        val log = SamsungCallLog()
        fun line(state: String, codec: String, session: Int = 7) = log.onLine(
            "         1798237493.671  2218  2621 I ImsCallSessionEventHandler: onImsCallEventHandler, CallStateEvent [sessionId=$session, state=$state, peer=xxxxx, " +
                "mSipErrorCode=0 - , Params=CallParams [mPLettering=null, mModifySupported=null, mAudioCodec=$codec, mNumberPlus=null, mCallState=8, mVcrtLocalTone=false]]",
        )
        val sim = nrSaSim(0, pci = 242)
        fun shown(of: SimRadio = sim, calling: Set<Int> = setOf(0)) = log.apply(readingOf(of), calling)
        fun codecs() = shown().snapshot.sims.single().diag?.speech
        assertFalse(log.onLine("         1798237493.671  2218  2621 I ImsCallSessionEventHandler: onImsCallEventHandler, ModifyCallEvent [sessionId=7]"))
        // Before there is sound the codec is only offered.
        for (state in listOf("CALLING", "TRYING", "SESSIONPROGRESS")) assertTrue(line(state, "EVS-SWB"))
        assertFalse(log.known)
        assertSame(sim, shown().snapshot.sims.single())
        line("EARLY_MEDIA_START", "AMR-NB")
        assertEquals(SpeechCodecs("AMR", "AMR"), codecs())
        line("ESTABLISHED", "AMR-WB")
        assertEquals(SpeechCodecs("AMR-WB", "AMR-WB"), codecs())
        assertEquals(true, shown().snapshot.sims.single().diag!!.callLink!!.outgoing)
        assertTrue(shown().stats.getValue(0).contains("AMR-WB"))
        // A codec of no known name is left out, the call stays.
        line("ESTABLISHED", "")
        assertEquals(SpeechCodecs(null, null), codecs())
        // The menu has the rate too, and no direction; the other SIM has no call.
        val menu = sim.copy(diag = com.efira.app.modem.qc.DiagStats(1_000L, emptyList(), speech = SpeechCodecs("AMR 12.2", "AMR 12.2"), ratesMeasured = false))
        assertEquals(menu.diag!!.copy(callLink = com.efira.app.modem.CallLink(null, null, null, outgoing = true)), shown(menu).snapshot.sims.single().diag)
        assertSame(sim, shown(calling = setOf(1)).snapshot.sims.single())
        // A second call with another codec.
        line("ESTABLISHED", "EVS-SWB")
        line("ESTABLISHED", "AMR-WB", session = 8)
        assertEquals(SpeechCodecs(null, null), codecs())
        line("ENDED", "AMR-WB", session = 8)
        assertEquals(SpeechCodecs("EVS-SWB", "EVS-SWB"), codecs())
        line("ENDED", "EVS-SWB")
        assertFalse(log.known)
    }

    @Test
    fun exynosNrSaGrantsOnlyWithTraffic() {
        val sim = nrSaSim(0, pci = 113, arfcn = 511_950, mcc = "520", mnc = "03")
        val rest = diagOf(ServiceModeScreens.E_NR_SA_REST, sim).diag!!.nr.single()
        assertNull(rest.mcs)
        assertNull(rest.ulMcs)
        assertNull(rest.layers)
        assertEquals(15, rest.cqi)
        assertEquals(2, rest.ri)
        val loaded = ServiceModeScreens.E_NR_SA_REST.map {
            when (it) {
                "TP DL: 0Mbps" -> "TP DL: 72Mbps"
                "MCS DL/UL : 0/26" -> "MCS DL/UL : 13/25"
                else -> it
            }
        }
        val busy = diagOf(loaded, sim).diag!!.nr.single()
        assertEquals(13.0, busy.mcs!!, 0.0)
        assertEquals(2.0, busy.layers!!, 0.0)
        assertNull(busy.ulMcs)
        // The typed form gives the modulation too; MCS 22 is 256QAM in TS 38.214 table 5.1.3.1-2.
        val typed = loaded.flatMap { if (it.startsWith("MCS DL/UL")) listOf("MCS DL:22 TYPE:256-QAM", "MCS UL:24 TYPE: 256-QAM") else listOf(it) }
        val t = diagOf(typed, sim).diag!!.nr.single()
        assertEquals(22.0, t.mcs!!, 0.0)
        assertEquals("256QAM", t.modulation)
        assertNull(t.ulModulation)
        // Idle: the report is the last connection's.
        val idle = diagOf(ServiceModeScreens.E_NR_SA_REST.map { if (it.startsWith("RRC:")) "RRC: IDLE" else it }, sim).diag!!.nr.single()
        assertNull(idle.cqi)
        assertNull(idle.ri)
    }

    @Test
    fun snapdragonConfiguredScellsWithoutFillerLevels() {
        val r = read(ServiceModeScreens.S_LTE_ADDED_ENDC)
        val sim = r.report!!.mergeInto(readingOf(lteSim(92, 850, "311", "480"))).reading.snapshot.sims.single()
        val scells = sim.diag!!.carriers.filter { it.slot > 0 }.sortedBy { it.slot }
        assertEquals(listOf(1, 1, 1, 1, 1), scells.map { it.state })
        assertEquals(listOf(55_936L, 55_738L, 55_540L, 56_134L, 66_786L), scells.map { it.earfcn })
        // -44 / -3 together is no measurement; an RSRQ of 655386 none either: nothing of those rows.
        assertEquals(listOf(-121.0, -125.0, null, null, null), scells.map { it.rsrp })
        assertEquals(listOf(-20.0, -12.0, null, null, null), scells.map { it.rsrq })
        assertTrue(scells.all { it.sinr == null })
        assertEquals(listOf(false, false, false, false, false), scells.map { it.ulConfigured })
        assertEquals(scells.map { it.earfcn!!.toInt() }, sim.secondary.filter { it.rat == Rat.LTE }.map { it.arfcn })
        assertEquals(listOf(9.05, 70.95), sim.diag!!.nr.single().let { listOf(it.bler, it.dlSlots) })
    }

    @Test
    fun snapdragonUplinkScellUnderAConfiguredOne() {
        val sim = diagOf(ServiceModeScreens.S_LTE_UL_ADDED, lteSim(211, 1300, "240", "01"))
        val s1 = sim.diag!!.carriers.single { it.slot == 1 }
        assertEquals(1, s1.state)
        assertEquals(true, s1.ulConfigured)
        assertEquals(18_497L, s1.ulEarfcn)
        assertEquals(-115.0, s1.rsrp!!, 0.0)
        // The SNR under `CA-Add` is no measurement.
        assertNull(s1.sinr)
        // The PCell's own uplink channel is not on the page.
        assertNull(sim.diag!!.carriers.single { it.slot == 0 }.ulEarfcn)
    }

    @Test
    fun snapdragonTransmissionModeOfThePcc() {
        val sim = diagOf(ServiceModeScreens.S_LTE_MOD_AFTER_CA, lteSim(44, 390, "234", "15"))
        val pcell = sim.diag!!.carriers.first { it.slot == 0 }
        assertEquals(4, pcell.transmissionMode)
        assertEquals("256QAM", pcell.modulation)
    }

    @Test
    fun mediatekGrantsChainsAndReportOnlyWhenConnected() {
        val sim = diagOf(ServiceModeScreens.M_LTE_NSA_FULL, lteSim(373, 1300, "244", "91"))
        val pcell = sim.diag!!.carriers.first { it.slot == 0 }
        assertEquals(14.0, pcell.cqi0!!, 0.0)
        assertEquals(2, pcell.rank)
        assertEquals(listOf(-105.0, -112.0), pcell.rsrpRx)
        assertEquals(listOf(-10.0, -10.0), pcell.rsrqRx)
        assertNull(pcell.sinrRx)
        val nr = sim.diag!!.nr.single()
        assertEquals(9, nr.cqi)
        assertEquals(2, nr.ri)
        // NR sends 1.1 Mbps and receives nothing: only the UL grant is this second's.
        assertEquals(20.0, nr.ulMcs!!, 0.0)
        assertEquals("256QAM", nr.ulModulation)
        assertEquals(1.0, nr.ulLayers!!, 0.0)
        assertNull(nr.mcs)
        assertNull(nr.layers)

        // VERIFY3 minor 2: an idle SA page keeps the last connection's report.
        val idle = read(ServiceModeScreens.M_NR_SA.map { if (it.startsWith("NR RRC")) "NR RRC: IDLE" else it }).report!!.nr!!
        val idleSim = SimRadio(1, 0, "Test", NetworkMode.NR_SA, listOf(RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "02", pci = 229, arfcn = 375_390)))
        val idleNr = read(ServiceModeScreens.M_NR_SA.map { if (it.startsWith("NR RRC")) "NR RRC: IDLE" else it }).report!!
            .mergeInto(readingOf(idleSim)).reading.snapshot.sims.single().diag!!.nr.single()
        assertNull(idleNr.cqi)
        assertNull(idleNr.ri)
        assertEquals(375_390, idle.arfcn)
        // An idle LTE page likewise.
        val idleLte = diagOf(ServiceModeScreens.M_LTE_NSA_FULL.map { if (it.startsWith("LTE RRC")) "LTE RRC: IDLE BAND: 3" else it }, lteSim(373, 1300, "244", "91"))
        assertNull(idleLte.diag!!.carriers.first { it.slot == 0 }.cqi0)
        assertNull(idleLte.diag!!.carriers.first { it.slot == 0 }.rank)
    }

    @Test
    fun ratesOfATechnologyAsAWhole() {
        fun totals(rows: List<String>) = read(rows).report!!.totals
        // Beside an NR leg its block splits one second between the two (203 + 18 = `TP ALL DL:221`); the LTE block's own
        // `LTE TP ALL DL:36Mbps` counts another one.
        assertEquals(
            SourceTotals(lteDown = 18.0, lteUp = 0.0, nrDown = 203.0, nrUp = 1.0, lteTxPower = 16.0, nrTxPower = 16.0),
            totals(ServiceModeScreens.E_LTE_ENDC_LOADED),
        )
        // No leg (its rows are all `--`): the LTE block's.
        assertEquals(SourceTotals(lteDown = 0.0, lteUp = 1.0, lteTxPower = 22.0), totals(ServiceModeScreens.E_LTE_CA_CONFIGURED))
        assertEquals(SourceTotals(lteDown = 0.0, lteUp = 0.0, lteTxPower = 3.0), totals(ServiceModeScreens.E_LTE_CA))
        // A page without the row: none, not 0.
        assertEquals(SourceTotals(lteTxPower = 21.0), totals(ServiceModeScreens.E_LTE_SHORT_CELL))
        assertEquals(SourceTotals(nrDown = 0.0, nrUp = 114.0, nrTxPower = 16.0), totals(ServiceModeScreens.E_NR_SA_SPLIT))
        assertEquals(SourceTotals(lteDown = 0.0, lteUp = 0.0, nrDown = 0.0, nrUp = 1.1, lteTxPower = 19.0, nrTxPower = 2.0), totals(ServiceModeScreens.M_LTE_NSA_FULL))
        assertEquals(SourceTotals(nrDown = 0.0, nrTxPower = 20.0), totals(ServiceModeScreens.M_NR_SA))
        // Snapdragon pages have powers only; one of a known channel is that channel's.
        assertNull(totals(ServiceModeScreens.S_LTE_CA))
        assertEquals(SourceTotals(nrTxPower = 15.0), totals(ServiceModeScreens.S26_NR_SA))
        assertNull(totals(ServiceModeScreens.S26_NR_SA_CA))
        assertNull(totals(ServiceModeScreens.S_LTE_NSA))
        assertNull(totals(ServiceModeScreens.S_LTE_UNDER_1X))
    }

    @Test
    fun noTransmitPowerWhileNothingIsSent() {
        // An idle page keeps the last connection's.
        fun idle(rows: List<String>, from: String, to: String) = read(rows.map { it.replace(from, to) }).report!!.totals
        val lte = idle(ServiceModeScreens.E_LTE_CA, "RRC: CONNECTED", "RRC: IDLE")!!
        assertNull(lte.lteTxPower)
        assertEquals(0.0, lte.lteDown!!, 0.0)
        assertNull(idle(ServiceModeScreens.E_NR_SA_REST, "RRC: CONNECTED", "RRC: IDLE")!!.nrTxPower)
        assertNull(read(ServiceModeScreens.S_LTE_CA.map { it.replace("LTE RRC:CONN", "LTE RRC:IDLE") }).report!!.primary!!.puschDbm)
        assertNull(idle(ServiceModeScreens.S26_NR_SA, "NR_RRC: CONNECTED", "NR_RRC: IDLE"))
        assertNull(idle(ServiceModeScreens.M_LTE_NSA_FULL, "LTE RRC: CONN", "LTE RRC: IDLE")!!.lteTxPower)
        assertNull(idle(ServiceModeScreens.M_LTE_NSA_FULL, "ENDC Status: Active", "ENDC Status: Inactive")!!.nrTxPower)
        assertNull(idle(ServiceModeScreens.M_NR_SA, "NR RRC: CONNECTED", "NR RRC: IDLE")!!.nrTxPower)
        // EN-DC gone: the leg sends nothing.
        assertNull(idle(ServiceModeScreens.E_LTE_ENDC_LOADED, "ENDC Status: Active", "ENDC Status: Inactive")!!.nrTxPower)
        // Numbers printed for none.
        assertNull(idle(ServiceModeScreens.E_LTE_CA, "Tx Pwr: 3", "Tx Pwr: 85")!!.lteTxPower)
    }

    @Test
    fun totalsReachTheReadingAndTheLog() {
        val sim = lteSim(446, 1275, "520", "04").let { sim -> sim.copy(cells = sim.cells.map { it.copy(cqi = 12) }) }
        val diag = diagOf(ServiceModeScreens.E_LTE_ENDC_LOADED, sim).diag!!
        assertEquals(221.0, diag.downMbps!!, 0.0)
        assertEquals(1.0, diag.upMbps!!, 0.0)
        assertEquals(221.0, diag.totalMbps, 0.0)
        // Two active SCells: no carrier's own rate can be told. Neither has an uplink, so UL is the PCell's.
        assertNull(diag.downMbpsOf(diag.carriers.first { it.slot == 0 }))
        assertEquals(0.0, diag.upMbpsOf(diag.carriers.first { it.slot == 0 })!!, 0.0)
        assertNull(diag.upMbpsOf(diag.carriers.first { it.slot > 0 }))
        // The rank last reported; Android's CQI where the page has none.
        val pcell = diag.carriers.first { it.slot == 0 }
        assertEquals(listOf(1L, 0L, 0L, 0L), pcell.ranks)
        assertEquals(12.0, pcell.cqi0!!, 0.0)
        assertEquals(14.0, diagOf(ServiceModeScreens.M_LTE_NSA_FULL, lteSim(373, 1300, "244", "91").let { s -> s.copy(cells = s.cells.map { it.copy(cqi = 7) }) }).diag!!.carriers.first { it.slot == 0 }.cqi0!!, 0.0)

        // Through a log and back; the history has the same rates and powers.
        val again = DiagStats.parse(JSONObject(diag.toJson().toString()))
        assertEquals(diag.totals, again.totals)
        assertEquals(221.0, again.downMbps!!, 0.0)
        val sample = com.efira.app.modem.sampleOf(at, sim.copy(diag = again, cells = diagOf(ServiceModeScreens.E_LTE_ENDC_LOADED, sim).cells))!!
        assertEquals(listOf(221.0, 1.0, 203.0, 1.0, 16.0, 16.0), listOf(sample.down, sample.up, sample.nrDown, sample.nrUp, sample.pusch, sample.nrPusch))

        // A page with no rate: unknown, in the history as well.
        val quiet = diagOf(ServiceModeScreens.S_LTE_MOD_AFTER_CA, lteSim(44, 390, "234", "15")).diag!!
        assertNull(quiet.downMbps)
        assertNull(quiet.upMbps)
        assertEquals(0.0, quiet.totalMbps, 0.0)
        assertFalse(DiagStats(1_000L, emptyList(), ratesMeasured = false).toJson().has("totals"))
        // A modem that counts has no use for them.
        assertEquals(0.0, DiagStats(1_000L, emptyList()).downMbps!!, 0.0)
    }

    @Test
    fun realThreeGPagesGiveNothing() {
        val s = read(ServiceModeScreens.S_WCDMA)
        assertEquals(ServiceModeKind.SNAPDRAGON_OTHER, s.kind)
        assertNull(s.report)
        assertTrue(s.fields.none { !it.startsWith("PLMN") && !it.startsWith("slot") })
        val e = read(ServiceModeScreens.E_WCDMA)
        assertEquals(ServiceModeKind.UNKNOWN, e.kind)
        assertNull(e.report)
        assertTrue(e.fields.isEmpty())
    }

    @Test
    fun ratesMeasuredRoundTrip() {
        val stats = DiagStats(windowMs = 1_000L, carriers = emptyList(), nr = emptyList(), ratesMeasured = false)
        val json = stats.toJson()
        assertEquals(1, json.optInt("no_rates"))
        assertFalse(DiagStats.parse(JSONObject(json.toString())).ratesMeasured)
        // Logs written before the field: rates measured.
        val old = DiagStats(windowMs = 1_000L, carriers = emptyList(), nr = emptyList()).toJson()
        assertFalse(old.has("no_rates"))
        assertTrue(DiagStats.parse(JSONObject(old.toString())).ratesMeasured)
    }
}
