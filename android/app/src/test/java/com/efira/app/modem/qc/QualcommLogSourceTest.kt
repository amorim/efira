package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.moto.MotoPace
import com.efira.app.modem.shizuku.SamsungSilentLog
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The readings made of the figures of modemd/efira-qlogd.c. */
class QualcommLogSourceTest {
    private fun nr(arfcn: Int, pci: Int, primary: Boolean, rsrp: Double) =
        """{"cc":${if (primary) 0 else 1},"pcell":$primary,"pci":$pci,"arfcn":$arfcn,"rsrp":$rsrp,"rsrq":-11.5,"sinr":5.0,"tb":0,"mbps":0.0}"""

    private fun stats(nr: List<String> = emptyList(), carriers: String = "", now: Long = 1_800_000_000_000, log: String = "reading") = JSONObject(
        """{"ok":true,"version":"efira-0","ms":1000,"logs":100,"sim":1,"carriers":[$carriers],"nr":[${nr.joinToString(",")}],"log":"$log","why":"","now":$now}""",
    )

    private val lte = """{"slot":0,"earfcn":1801,"pci":183,"state":2,"band":3,"bw":20.0,"rsrp":-100.0,"rsrq":-12.0,"sinr":5.0}"""

    private fun phone(vararg sims: SimRadio) = RadioSnapshot(SourceKind.ANDROID, 0, sims.toList())
    private fun android(slot: Int, mode: NetworkMode, vararg cells: RadioCell) = SimRadio(slot + 11, slot, "Name ${slot + 1}", mode, cells.toList())

    /** What the helper answers, by command; "stats" by SIM, in turn. */
    private class Helper(val answers: MutableMap<Int, ArrayDeque<JSONObject>>) : HelperLink {
        val asked = ArrayList<JSONObject>()
        override fun ensure() = Unit
        override fun request(body: JSONObject): JSONObject {
            asked += JSONObject(body.toString())
            return when (body.getString("cmd")) {
                "stats" -> answers.getValue(body.getInt("sim")).let { if (it.size > 1) it.removeFirst() else it.first() }
                "l3" -> JSONObject().put("msgs", JSONArray(if (body.getLong("since") == 0L) """[{"n":1,"t":5,"sim":2,"code":47137,"hex":"0102"}]""" else "[]")).put("last", 1)
                else -> JSONObject().put("msgs", JSONArray()).put("last", 0)
            }
        }

        override fun requestBytes(body: JSONObject) = JSONObject() to ByteArray(0)
        override fun close() = Unit
        override fun stop() = Unit
    }

    private fun source(helper: Helper) = QualcommLogSource(helper, rawDiag = { 0 }, intervalMs = { 0L }, clock = { 1L })
    private val same = JSONObject("""{"ok":true,"logs":100,"same":true,"log":"reading","why":""}""")

    @Test
    fun androidNamesTheSimAndTheCellOfTheSameChannelAndPci() {
        val cell = RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "02", tac = 7, cellId = 42, pci = 342, arfcn = 372750)
        val reading = QualcommLogSource.reading(
            5, listOf(null, stats(listOf(nr(372750, 342, true, -96.0), nr(156510, 421, false, -98.0))).toString()),
            phone(android(1, NetworkMode.NR_SA, cell)),
        )!!
        val sim = reading.snapshot.sims.single()
        assertEquals(SourceKind.QUALCOMM, reading.snapshot.source)
        assertEquals(5, reading.snapshot.takenAt)
        assertEquals(listOf(1, 12, "Name 2", NetworkMode.NR_SA), listOf(sim.slot, sim.subscriptionId, sim.carrier, sim.mode))
        assertEquals(listOf("262", "02", 7, 42L, -96.0), sim.primary!!.let { listOf(it.mcc, it.mnc, it.tac, it.cellId, it.rsrp) })
        assertNull(sim.secondary.single().cellId)
        assertEquals(setOf(1), reading.stats.keys)
    }

    @Test
    fun aWidthTheLogHasNotToldIsAndroids() {
        fun read(figures: String, android: RadioCell) = QualcommLogSource.reading(5, listOf(stats(carriers = figures).toString(), null), phone(android(0, NetworkMode.LTE, android)))!!
            .snapshot.sims.single().primary!!
        val untold = lte.replace("\"bw\":20.0,", "")
        val cell = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 183, arfcn = 1801, bandwidthKhz = 15_000)
        assertEquals(15_000, read(untold, cell).bandwidthKhz)
        assertEquals("RSRP - RSRQ + 10 lg 75", -69.25, read(untold, cell).rssi!!, 0.01)
        assertEquals("the modem's own goes first", 20_000, read(lte, cell).bandwidthKhz)
        assertNull("of another cell it says nothing", read(untold, cell.copy(pci = 184)).bandwidthKhz)
    }

    @Test
    fun aCellAndroidStillHasOfBeforeAHandoverNamesNothing() {
        val old = RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "02", tac = 7, cellId = 42, pci = 341, arfcn = 372750)
        val reading = QualcommLogSource.reading(5, listOf(stats(listOf(nr(372750, 342, true, -96.0))).toString(), null), phone(android(0, NetworkMode.NR_SA, old)))!!
        assertNull(reading.snapshot.sims.single().primary!!.cellId)
        assertEquals("Name 1", reading.snapshot.sims.single().carrier)
    }

    @Test
    fun aCellKeepsItsIdentityWhileTheModemStaysOnIt() {
        val names = CellNames()
        val cell = RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "262", mnc = "02", tac = 7, cellId = 42, pci = 183, arfcn = 1801)
        fun read(figures: String, vararg cells: RadioCell) =
            QualcommLogSource.reading(5, listOf(figures, null), phone(android(0, NetworkMode.LTE, *cells)), names)!!.snapshot.sims.single().primary!!
        val here = stats(carriers = lte).toString()
        val next = stats(carriers = lte.replace("183", "184")).toString()
        assertNull(read(here).cellId)
        assertEquals(42L, read(here, cell).cellId)
        // After a radio link failure Android lists no cell, or one it cannot name.
        assertEquals(listOf("262", "02", 7, 42L), read(here).let { listOf(it.mcc, it.mnc, it.tac, it.cellId) })
        assertEquals(42L, read(here, cell.copy(mcc = null, mnc = null, tac = null, cellId = null)).cellId)
        // What Android says now is newer.
        assertEquals(43L, read(here, cell.copy(cellId = 43)).cellId)
        assertEquals(43L, read(here).cellId)
        // Another cell has no name of it, and coming back it is asked for anew.
        assertNull(read(next).cellId)
        assertNull(read(here).cellId)
    }

    @Test
    fun theRssiFollowsFromRsrpRsrqAndTheWidth() {
        fun rssi(carrier: String) = QualcommLogSource.reading(5, listOf(stats(carriers = carrier).toString(), null), null)!!.snapshot.sims.single().primary!!.rssi
        assertEquals(-68.0, rssi(lte)!!, 0.001)
        assertNull(rssi(lte.replace("\"bw\":20.0,", "")))
    }

    @Test
    fun aSimTheModemHasNothingForIsAsAndroidHasIt() {
        val gsm = RadioCell(Rat.GSM, CellRole.PRIMARY, cellId = 9, arfcn = 4)
        val both = phone(android(0, NetworkMode.GSM, gsm), android(1, NetworkMode.LTE))
        val reading = QualcommLogSource.reading(5, listOf(stats().toString(), stats(carriers = lte).toString()), both)!!
        assertEquals(listOf(NetworkMode.GSM, NetworkMode.LTE), reading.snapshot.sims.map { it.mode })
        assertEquals(1801, reading.snapshot.sims[1].primary!!.arfcn)
        assertEquals(setOf(1), reading.stats.keys)
        // Nothing for any SIM: Android's own reading stands.
        assertNull(QualcommLogSource.reading(5, listOf(stats().toString(), stats().toString()), both))
        // A radio the phone has no SIM in is not shown.
        assertNull(QualcommLogSource.reading(5, listOf(stats(carriers = lte).toString(), stats().toString()), phone(android(1, NetworkMode.LTE))))
    }

    @Test
    fun betweenTwoPiecesOfTheLogTheReadingIsHeld() {
        val helper = Helper(mutableMapOf(1 to ArrayDeque(listOf(stats(), same)), 2 to ArrayDeque(listOf(stats(carriers = lte), same))))
        val source = source(helper)
        val signals = ArrayList<QcLogRaw>()
        source.onLogs = { signals += it }
        val first = source.round(null) as Reading.Cells
        assertFalse(first.held)
        assertEquals(1_800_000_000_000, first.snapshot.takenAt)
        val second = source.round(null) as Reading.Cells
        assertTrue(second.held)
        assertEquals(first.snapshot, second.snapshot)
        assertEquals(1, signals.size)
        // The first SIM's answer is waited for, the second's is not.
        assertEquals(listOf(700, 0), helper.asked.filter { it.getString("cmd") == "stats" }.take(2).map { it.getInt("wait") })
        assertTrue(source.readsLog)
    }

    @Test
    fun nothingIsReadBeforeTheFirstLogOrWhileTheLoggerIsNotOn() {
        val none = JSONObject("""{"ok":true,"logs":0,"log":"reading","why":""}""")
        val source = source(Helper(mutableMapOf(1 to ArrayDeque(listOf(none, stats(log = "otp"), JSONObject("""{"ok":true,"logs":0,"log":"failed","why":"no trace"}"""))), 2 to ArrayDeque(listOf(stats())))))
        assertNull(source.round(null))
        assertEquals(SamsungSilentLog.State.Starting, source.logState.value)
        assertNull(source.round(null))
        assertEquals(SamsungSilentLog.State.NeedsOtp, source.logState.value)
        assertNull(source.round(null))
        assertEquals(SamsungSilentLog.State.Failed("no trace"), source.logState.value)
    }

    @Test
    fun theTimeBetweenTwoHelpersIsNoPauseOfTheLog() = runBlocking {
        // The first is stopped before a log came, the second has some at once.
        val none = JSONObject("""{"ok":true,"logs":0,"log":"reading","why":""}""")
        val source = source(Helper(mutableMapOf(1 to ArrayDeque(listOf(none, stats())), 2 to ArrayDeque(listOf(stats(carriers = lte))))))
        var now = 1_000L
        val pace = MotoPace { now }
        source.onFresh = pace::pause
        source.onStats = { pace.saw(it.optLong("logs"), 1_000_000.0) }
        val base = flow<Reading> { emit(Reading.Cells(phone())) }
        repeat(2) {
            source.overShell(base, { true }, { true }).toList()
            now += 28_000
        }
        assertEquals("nothing measured\n", pace.report())
    }
}
