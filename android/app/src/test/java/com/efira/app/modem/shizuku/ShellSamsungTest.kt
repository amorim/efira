package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The `ModemServiceMode:I` reader: complete screens only, freshness, the journal, and the capture for the archive. */
class ShellSamsungTest {
    private val sec = 1_797_762_380L

    @Before
    fun clearTrace() = ServiceModeTrace.reset()

    private fun reading(now: Long, vararg sims: SimRadio) = Reading.Cells(RadioSnapshot(SourceKind.SHIZUKU, takenAt = now, sims = sims.toList()))

    private val s26Sim = SimRadio(
        2, 1, "Test", NetworkMode.NR_SA,
        listOf(RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "02", pci = 586, arfcn = 372_750, band = 3, rsrp = -86.0)),
    )

    @Test
    fun aScreenFedRowByRowGivesOneReportAndOneJournalLine() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        val journalBefore = ModemJournal.recent().count { it.text.startsWith("Samsung ServiceMode") }
        // Row by row: nothing is reported while the screen is incomplete.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S_NR_SA_N41, sec)) {
            reader.onLine(line)
            assertNull(reader.fresh(now))
        }
        now += ServiceModeLog.QUIET_MS
        val report = reader.fresh(now)!!
        assertEquals(15.0, report.nr!!.sinr!!, 0.0)
        val lines = ModemJournal.recent().filter { it.text.startsWith("Samsung ServiceMode") }.drop(journalBefore)
        assertEquals(listOf("Samsung ServiceMode: NR SA"), lines.map { it.text })
        assertTrue(reader.status!!, reader.status!!.contains("n41+n41 · RSRP RSRQ SINR width SCS Tx BLER CA"))

        // The next screen's first rows do not replace the complete report.
        val next = ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA_EARLIER, sec + 1)
        now = (sec + 1) * 1_000L
        reader.onLine(next[0])
        reader.onLine(next[1])
        assertEquals(15.0, reader.fresh(now)!!.nr!!.sinr!!, 0.0)
        for (line in next.drop(2)) reader.onLine(line)
        now += ServiceModeLog.QUIET_MS
        assertEquals(26.0, reader.fresh(now)!!.nr!!.sinr!!, 0.0)
        // Another cell of the same technology is no news for the journal.
        assertEquals(1, ModemJournal.recent().filter { it.text.startsWith("Samsung ServiceMode") }.drop(journalBefore).size)
    }

    @Test
    fun nrNeighboursLeftOverOnLteAreNotShown() {
        var now = sec * 1_000L
        var at = sec
        val reader = ShellSamsung(clock = { now })
        fun near(page: List<String>, row: String, after: Long = 2): List<Double> {
            at += after
            for (line in ServiceModeScreens.log(page.map { if (it.startsWith("372750/814/")) row else it }, at)) reader.onLine(line)
            now = at * 1_000L + ServiceModeLog.QUIET_MS
            return reader.fresh(now)!!.nrNeighbours.map { it.rsrp }
        }
        val sa = ServiceModeScreens.E_NR_SA_N3_N78
        val nsa = ServiceModeScreens.E_LTE_NSA_NR_CA
        val lte = ServiceModeScreens.E_LTE_CA.filterNot { it.startsWith("RRC:") } + listOf("RRC: CONNECTED", "Neighbor Cell Info", "ARFCN/PCI/RSRP/RSRQ", "372750/814/-103/-16")
        assertEquals(listOf(-104.0), near(sa, "372750/814/-104/-18"))
        // Off the NR cell the rows stay as they were, or as the last moment on it left them.
        assertEquals(emptyList<Double>(), near(lte, "372750/814/-103/-16"))
        assertEquals(emptyList<Double>(), near(lte, "372750/814/-103/-16", after = 8))
        // Moving, they are measured; still for a minute, no longer.
        assertEquals(listOf(-105.0), near(lte, "372750/814/-105/-16"))
        assertEquals(listOf(-105.0), near(lte, "372750/814/-105/-16", after = 50))
        assertEquals(emptyList<Double>(), near(lte, "372750/814/-105/-16", after = 20))
        // Beside a leg they are its neighbours.
        assertEquals(listOf(-105.0), near(nsa, "372750/814/-105/-16"))
        assertEquals(emptyList<Double>(), near(lte, "372750/814/-105/-16"))
    }

    @Test
    fun aScreenWhoseRowsComeLateIsNotCutShort() {
        // The phone is busy: the rows, logged within milliseconds, reach the reader a second later and one by one.
        var now = sec * 1_000L + 1_000
        val reader = ShellSamsung(clock = { now })
        for (line in ServiceModeScreens.log(ServiceModeScreens.E_LTE_ENDC_LOADED, sec)) {
            reader.onLine(line)
            assertNull(reader.fresh(now))
            now += 10
        }
        now += ServiceModeLog.QUIET_MS
        assertEquals(setOf(1, 2), reader.fresh(now)!!.secondaries.keys)
    }

    @Test
    fun staleReplayMenuAndOnDestroy() {
        var now = (sec + 30) * 1_000L
        val reader = ShellSamsung(clock = { now })
        // A screen replayed from the buffer, 30 s old, is not reported.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec)) reader.onLine(line)
        now += ServiceModeLog.QUIET_MS
        assertNull(reader.fresh(now))
        assertTrue(ServiceModeTrace.text()!!.contains("no report because: stale"))

        // Fresh page, then the SIM menu: the menu ends the report.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec + 30)) reader.onLine(line)
        now += ServiceModeLog.QUIET_MS
        assertTrue(reader.active)
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_MENU, sec + 31)) reader.onLine(line)
        now = (sec + 31) * 1_000L + ServiceModeLog.QUIET_MS
        assertNull(reader.fresh(now))
        assertEquals(ServiceModeKind.MENU, reader.reading(now).kind)
        assertTrue(ServiceModeTrace.text()!!.contains("no report because: menu"))

        // A page again, then onDestroy: gone at once.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec + 32)) reader.onLine(line)
        now = (sec + 32) * 1_000L + ServiceModeLog.QUIET_MS
        assertTrue(reader.reading(now).fresh)
        reader.onLine(ServiceModeScreens.destroyed(sec + 33))
        now = (sec + 33) * 1_000L
        assertFalse(reader.reading(now).fresh)
        // The closed screen's kind is gone with it; when it was last heard is not.
        assertNull(reader.reading(now).kind)
        assertEquals((sec + 32) * 1_000L, reader.reading(now).rowAt)

        // Fresh reports expire after FRESH_MS.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec + 34)) reader.onLine(line)
        now = (sec + 34) * 1_000L + ServiceModeLog.QUIET_MS
        assertTrue(reader.active)
        now += ShellSamsung.FRESH_MS
        assertFalse(reader.active)
    }

    @Test
    fun aScreenIsAnnouncedOnceItsRowsStop() {
        var now = sec * 1_000L
        var rows = 0
        var screens = 0
        val reader = ShellSamsung(clock = { now }, onRow = { rows++ }, onScreen = { screens++ })
        val log = ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec)
        for (line in log) reader.onLine(line)
        assertEquals(log.size, rows)
        reader.settle()
        assertEquals(0, screens)
        now += ServiceModeLog.QUIET_MS
        reader.settle()
        reader.settle()
        assertEquals(1, screens)
        // A menu is no screen with figures.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_MENU, sec + 1)) reader.onLine(line)
        now = (sec + 1) * 1_000L + ServiceModeLog.QUIET_MS
        reader.settle()
        assertEquals(1, screens)
    }

    @Test
    fun closedIsSaidOnlyWhenTheMenuStaysAway() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        val before = ModemJournal.recent().size
        fun said() = ModemJournal.recent().drop(before).count { it.text == "Samsung ServiceMode closed" }
        fun page(at: Long) {
            for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, at)) reader.onLine(line)
            now = at * 1_000L + ServiceModeLog.QUIET_MS
            assertTrue(reader.active)
        }
        // Closed and opened for the other SIM.
        page(sec)
        reader.onLine(ServiceModeScreens.destroyed(sec + 1))
        page(sec + 3)
        now += ShellSamsung.CLOSED_MS
        reader.settle()
        assertEquals(0, said())
        page(sec + 20)
        reader.onLine(ServiceModeScreens.destroyed(sec + 21))
        now += ShellSamsung.CLOSED_MS
        reader.settle()
        reader.settle()
        assertEquals(1, said())
    }

    @Test
    fun captureKeepsTheLastScreenWithCarrierAggregationAndInACall() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        fun page(rows: List<String>, at: Long) {
            for (line in ServiceModeScreens.log(rows, at)) reader.onLine(line)
            now = at * 1_000L + ServiceModeLog.QUIET_MS
            assertNotNull(reader.fresh(now))
        }
        page(ServiceModeScreens.E_LTE_CA, sec)
        // The last screen itself is not written twice.
        assertFalse(ServiceModeTrace.text()!!.contains("last screen with"))
        val plain = ServiceModeScreens.E_LTE_CA.filterNot { it.startsWith("(S") || it.startsWith("CA:") }
        page(plain + listOf("RAT:MO VoLTE, CODEC:EVS_SWB(32K)", "VC:DL : 24.400k, UL : 24.400k"), sec + 1)
        page(plain, sec + 2)
        val text = ServiceModeTrace.text()!!
        assertEquals(1, text.split("== last screen with carrier aggregation ==").size - 1)
        assertEquals(1, text.split("== last screen in a call ==").size - 1)
        assertTrue(text.contains("| RAT:MO VoLTE, CODEC:EVS_SWB(32K)"))
        assertTrue(text.contains("| CA:ADDED, SC_NUM:3"))
    }

    @Test
    fun captureKeepsAnActivatedAndAMixedScreenApart() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        fun page(rows: List<String>, at: Long) {
            for (line in ServiceModeScreens.log(rows, at)) reader.onLine(line)
            now = at * 1_000L + ServiceModeLog.QUIET_MS
            assertNotNull(reader.fresh(now))
        }
        val configured = ServiceModeScreens.E_LTE_CA_CONFIGURED
        val activated = configured.filterNot { it.startsWith("(S") && "ADD," in it }.map { if (it.startsWith("CA:")) "CA:ACTIVATED, SC_NUM:2" else it }
        val mixed = configured.filterNot { it.startsWith("(S1)ADD") }.map { if (it.startsWith("CA:")) "CA:ACTIVATED, SC_NUM:1" else it }
        page(mixed, sec)
        page(activated, sec + 1)
        page(configured, sec + 2)
        val text = ServiceModeTrace.text()!!
        val ofActive = text.substringAfter("== last screen with an activated SCell ==").substringBefore("\n==")
        assertTrue(ofActive.contains("| CA:ACTIVATED, SC_NUM:2"))
        val ofMixed = text.substringAfter("== last screen with activated and configured SCells ==").substringBefore("\n==")
        assertTrue(ofMixed.contains("| CA:ACTIVATED, SC_NUM:1") && ofMixed.contains("| (S2)ADD,WB_CQI:--,RI:--"))
        // The last screen has carrier aggregation itself, configured only.
        assertFalse(text.contains("== last screen with carrier aggregation"))
    }

    @Test
    fun aCallIsOnlyOnTheSimThatHasIt() {
        var now = sec * 1_000L
        var calling = emptySet<Int>()
        val reader = ShellSamsung(clock = { now }, calling = { calling })
        val quiet = ServiceModeScreens.E_LTE_CA_CONFIGURED
        val talking = quiet + listOf("RAT:MO VoLTE, CODEC:EVS_SWB(32K", "VC:DL : 24.400k, UL : 24.400k")
        fun sim(slot: Int, here: Boolean) = SimRadio(
            slot + 1, slot, "Test", NetworkMode.LTE,
            listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "520", mnc = "47", pci = if (here) 251 else 7, arfcn = if (here) 39_248 else 300)),
        )
        var at = sec
        /** The codec the reading shows; the menu is on the page of the SIM in [slot], those in [calls] have a call. */
        fun codec(rows: List<String>, slot: Int, vararg calls: Int): String? {
            calling = calls.toSet()
            for (line in ServiceModeScreens.log(rows, at)) reader.onLine(line)
            now = at * 1_000L + ServiceModeLog.QUIET_MS
            at++
            val read = reader.apply(reading(now, sim(0, slot == 0), sim(1, slot == 1)))
            val diag = read.snapshot.sims[slot].diag!!
            assertEquals(diag.speech == null, diag.callLink == null)
            return diag.speech?.down
        }
        assertEquals("EVS-SWB 24.4", codec(talking, 0, 0))
        assertNull(codec(talking, 1, 0))
        // Hung up: the rows stay for a screen, still the first SIM's.
        assertNull(codec(talking, 1))
        assertNull(codec(quiet, 1))
        // The second SIM's own call, then a phone that doesn't tell the SIMs apart.
        assertEquals("EVS-SWB 24.4", codec(talking, 1, 1))
        assertNull(codec(talking, 0, 1))
        assertNull(codec(quiet, 0))
        assertEquals("EVS-SWB 24.4", codec(talking, 1))
    }

    @Test
    fun scellsKeepTheirLevelsOverAScreenWithoutThem() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        val activated = ServiceModeScreens.E_LTE_CA_CONFIGURED.filterNot { it.startsWith("(S") && "ADD," in it }.map { if (it.startsWith("CA:")) "CA:ACTIVATED, SC_NUM:2" else it }
        val blank = activated.map { row -> if (row.startsWith("(S") && "RSRP:" in row) row.replace(Regex("RSRP:.*"), "RSRP:0,RSRQ:0,SINR: 9") else row }
        val sim = SimRadio(1, 0, "Test", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "520", mnc = "47", pci = 251, arfcn = 39_248)))
        fun scells(rows: List<String>, at: Long): List<Pair<Double?, Double?>> {
            for (line in ServiceModeScreens.log(rows, at)) reader.onLine(line)
            now = at * 1_000L + ServiceModeLog.QUIET_MS
            val read = reader.apply(reading(now, sim)).snapshot.sims.single()
            val cells = read.secondary.map { it.rsrp to it.rsrq }
            // The matrix has what the table has.
            assertEquals(cells, read.diag!!.carriers.filter { it.slot > 0 }.map { it.rsrp to it.rsrq })
            return cells
        }
        val measured = listOf<Pair<Double?, Double?>>(-95.0 to -10.0, -95.0 to -9.0)
        assertEquals(measured, scells(activated, sec))
        assertEquals(measured, scells(blank, sec + 2))
        assertEquals(listOf<Pair<Double?, Double?>>(null to null, null to null), scells(blank, sec + 5))
        // Levels Android's reading brought (kept there from before) are not taken for the menu's own.
        val listed = sim.copy(cells = sim.cells + RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 251, arfcn = 39_050, rsrp = -99.0, rsrq = -11.0))
        fun first(android: SimRadio, rows: List<String>, at: Long): Double? {
            for (line in ServiceModeScreens.log(rows, at)) reader.onLine(line)
            now = at * 1_000L + ServiceModeLog.QUIET_MS
            return reader.apply(reading(now, android)).snapshot.sims.single().secondary.first().rsrp
        }
        assertEquals(-95.0, first(listed, activated, sec + 7)!!, 0.0)
        assertEquals(-99.0, first(listed, blank, sec + 9)!!, 0.0)
        assertEquals(-95.0, first(sim, blank, sec + 10)!!, 0.0)
        assertNull(first(sim, blank, sec + 12))
        // Configured only and not in Android's list: the same.
        fun configured(rows: List<String>, at: Long): List<Pair<Double?, Double?>> {
            for (line in ServiceModeScreens.log(rows.map { if (it.startsWith("CA:")) "CA:ADDED, SC_NUM:2" else it }, at)) reader.onLine(line)
            now = at * 1_000L + ServiceModeLog.QUIET_MS
            val read = reader.apply(reading(now, sim)).snapshot.sims.single()
            val cells = read.secondary.map { it.rsrp to it.rsrq }
            assertEquals(cells, read.diag!!.carriers.filter { it.slot > 0 }.map { it.rsrp to it.rsrq })
            return cells
        }
        assertEquals(measured, configured(activated, sec + 13))
        assertEquals(measured, configured(blank, sec + 14))
        assertEquals(listOf<Pair<Double?, Double?>>(null to null, null to null), configured(blank, sec + 18))
    }

    @Test
    fun applyMergesIntoTheMatchingSimAndSaysWhichOne() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec)) reader.onLine(line)
        now += 500
        val other = s26Sim.copy(subscriptionId = 1, slot = 0, cells = listOf(RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "02", pci = 12, arfcn = 372_750)))
        val merged = reader.apply(reading(now, other, s26Sim))
        assertEquals(19.0, merged.snapshot.sims[1].primary!!.sinr!!, 0.0)
        assertNull(merged.snapshot.sims[0].primary!!.sinr)
        assertEquals(ServiceModeReading(true, 1, ServiceModeKind.SNAPDRAGON_NR, merged = true, rowAt = sec * 1_000L), reader.reading(now))
        assertTrue(ServiceModeTrace.text()!!.contains("into SIM 2"))
    }

    @Test
    fun captureHoldsTheLastScreenMaskedAndCut() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        // Before any row: the archive says so.
        ServiceModeTrace.readerStarted(now)
        assertTrue(ServiceModeTrace.text()!!.contains("no report because: no rows"))

        val long = ServiceModeScreens.S_LTE_NSA + (1..200).map { "FILLER ROW $it " + "x".repeat(80) }
        for (line in ServiceModeScreens.log(long, sec)) reader.onLine(line)
        now += ServiceModeLog.QUIET_MS
        assertNotNull(reader.fresh(now))
        val text = ServiceModeTrace.text()!!
        assertTrue(text.contains("kind: SNAPDRAGON_LTE, rows: 160"))
        assertTrue(text.contains("| GUTI:420-4-180-a0-********"))
        assertFalse(text.contains("1234abc"))
        assertTrue(text.contains("  NR ARFCN=528996"))
        assertTrue(text.contains("  PUCCH Tx=23.0 dBm"))
        assertTrue(text.contains("  NR_ANT MAX RSRP: -59"))
        assertTrue(text.lines().filter { it.startsWith("| ") }.all { it.length <= 2 + 64 })
        assertEquals(1, text.split("== last screen ==").size - 1)

        // Window events go to the same file and survive the reader.
        reader.stop()
        ServiceModeTrace.window("error", "no_sim_row: SIM 2 row not found [displays 0,7, ours 7: no text]")
        assertTrue(ServiceModeTrace.text()!!.contains("error: "))
        assertTrue(ServiceModeTrace.text()!!.contains("| GUTI:420-4-180-a0-********"))
        // A window error's detail joins a page's first rows: its GUTI is masked too.
        ServiceModeTrace.window("error", "other_sim: *#0011# shows SIM 1 [EMM(registered-0) TAC(4321) / GUTI:311-480-84fa-8a-1234abcd / LTE RRC:CONN]")
        val masked = ServiceModeTrace.text()!!
        assertTrue(masked.contains("GUTI:311-480-84fa-8a-******** / LTE RRC:CONN"))
        assertFalse(masked.contains("1234abcd"))
    }
}
