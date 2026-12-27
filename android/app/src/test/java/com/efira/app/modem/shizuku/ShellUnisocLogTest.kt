package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.mtk.MtkSignal
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.QcLogRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/** The modem's log read as the shell user: its cells beside Android's, the events of both, the logger left on. */
class ShellUnisocLogTest {
    private fun sim(mode: NetworkMode, vararg cells: RadioCell, carrier: String = "") =
        SimRadio(subscriptionId = 3, slot = 0, carrier = carrier, mode = mode, cells = cells.toList())

    private fun reading(sim: SimRadio, source: SourceKind = SourceKind.ANDROID, at: Long = 1_000) = Reading.Cells(RadioSnapshot(source, at, listOf(sim)))

    private val anchor = RadioCell(Rat.LTE, CellRole.PRIMARY, "001", "01", 7, 0xABCDE05, 254, 100, 1, 20_000, rsrp = -105.0, rsrq = -10.0, timingAdvance = 3)
    private val leg = RadioCell(Rat.NR, CellRole.SECONDARY, "001", "01", pci = 342, arfcn = 372_750, band = 3, bandwidthKhz = 20_000, rsrp = -104.0)
    private val bare = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 254, arfcn = 100, band = 1, rsrp = -102.5, rsrq = -10.1, sinr = 7.8)
    private val bareLeg = RadioCell(Rat.NR, CellRole.SECONDARY, pci = 342, arfcn = 372_750, rsrp = -103.7, sinr = -1.5, beam = 2)

    @Test
    fun whatTheLogDoesNotNameStaysAndroids() {
        val trace = reading(sim(NetworkMode.NR_NSA, bare, bareLeg), SourceKind.UNISOC, 900)
        val shown = ShellUnisocLog.merged(trace, reading(sim(NetworkMode.NR_NSA, anchor, leg, carrier = "Test"))).snapshot
        assertEquals(SourceKind.SHIZUKU, shown.source)
        assertEquals(1_000, shown.takenAt)
        val sim = shown.sims.single()
        assertEquals("Test", sim.carrier)
        val cell = sim.primary!!
        assertEquals(listOf<Any?>("001", "01", 7, 0xABCDE05L, 20_000, 3), listOf(cell.mcc, cell.mnc, cell.tac, cell.cellId, cell.bandwidthKhz, cell.timingAdvance))
        // The levels are the modem's.
        assertEquals(-102.5, cell.rsrp!!, 0.0)
        assertEquals(listOf<Any?>("001", 3, 20_000, -103.7, 2), sim.secondary.single().let { listOf(it.mcc, it.band, it.bandwidthKhz, it.rsrp, it.beam) })
    }

    /** Android is asked less often only while no SIM depends on it. */
    @Test
    fun theLogHasEverySimOrNot() {
        val one = reading(sim(NetworkMode.LTE, anchor))
        val both = one.copy(snapshot = one.snapshot.copy(sims = one.snapshot.sims + one.snapshot.sims.single().copy(slot = 1)))
        assertEquals(listOf(true, false, true, true), listOf(one to one, one to both, both to both, both to one).map { (trace, base) -> ShellUnisocLog.covers(trace, base) })
    }

    @Test
    fun anotherCellKeepsItsNameToItself() {
        val trace = reading(sim(NetworkMode.LTE, bare.copy(pci = 337, arfcn = 6_300)), SourceKind.UNISOC)
        val cell = ShellUnisocLog.merged(trace, reading(sim(NetworkMode.LTE, anchor))).snapshot.sims.single().primary!!
        assertNull(cell.cellId)
        assertNull(cell.bandwidthKhz)
    }

    @Test
    fun theWidthGoesToTheCarriersFiguresToo() {
        val diag = DiagStats.parse(org.json.JSONObject("""{"window_ms":1000,"exact":true,"carriers":[{"slot":0,"earfcn":100,"pci":254,"state":2,"rsrp":-102.5,"tb":0,"mbps_sched":0}],"measured":false}"""))
        val shown = ShellUnisocLog.merged(reading(sim(NetworkMode.LTE, bare).copy(diag = diag), SourceKind.UNISOC), reading(sim(NetworkMode.LTE, anchor)))
        assertEquals(20.0, shown.snapshot.sims.single().diag!!.carriers.single().bandwidthMhz!!, 0.0)
        assertTrue("20" in shown.stats.getValue(0))
    }

    private fun processor() = ModemProcessor(MessageDecoder { FileInputStream(File("src/main/assets", it)) })
    private val lteOnly = sim(NetworkMode.LTE, anchor)
    private val withLeg = sim(NetworkMode.NR_NSA, anchor, leg)

    @Test
    fun theLegIsTheSignallingsToNameWhereItIsHeard() {
        val alone = processor()
        alone.onReading(reading(lteOnly, SourceKind.SHIZUKU, 10_000).snapshot)
        assertEquals(listOf("NR_SCG_Addition_Success"), alone.onReading(reading(withLeg, SourceKind.SHIZUKU, 11_000).snapshot).map { it.title })

        val heard = processor()
        val paging = MtkSignal.log(QcLogRaw(1, 9_000, 1, MtkSignal.OTA, MtkSignal.otaPayload(704, 100, 254, byteArrayOf(0x40, 0x03, 0x8F.toByte(), 0xB8.toByte(), 0xFC.toByte(), 0x4A, 0x70))))!!
        heard.onLogs(listOf(paging))
        heard.onReading(reading(lteOnly, SourceKind.SHIZUKU, 10_000).snapshot)
        assertEquals(emptyList<String>(), heard.onReading(reading(withLeg, SourceKind.SHIZUKU, 11_000).snapshot).map { it.title })
        // Its log is over: the readings are all there is.
        assertEquals(listOf("NR_SCG_Removal_Success"), heard.onReading(reading(lteOnly, SourceKind.SHIZUKU, 400_000).snapshot).map { it.title })
    }

    @Test
    fun aLoggerLeftOnIsSwitchedOffWithItsOwnLogsAlone() {
        val folder = File.createTempFile("guard", "").apply { delete(); mkdir() }
        val calls = File(folder, "calls")
        val logger = File(folder, "logger").apply { writeText("#!/bin/sh\necho \"$@\" >> $calls\n"); setExecutable(true) }
        val mark = File(folder, "mark")
        fun run(script: String) = assertEquals(0, ProcessBuilder("/bin/sh", "-c", script).start().waitFor())
        val own = File(folder, "md_1.log").apply { writeText("a") }
        val other = File(folder, "md_2.log").apply { writeText("b") }
        // A run that is no more (no such process), and the file it named.
        val gone = LoggerGuard(mark.path, 99_999_999, folder.path)
        val left = File(folder, "mark.99999999")
        run(gone.arm(logger.path))
        run(gone.made(own.path))
        assertEquals(listOf(own.path), left.readLines())
        run(LoggerGuard(mark.path, 5, folder.path).recover(logger.path))
        assertEquals("setlog modem off", calls.readText().trim())
        assertEquals(listOf(false, true, false), listOf(own.exists(), other.exists(), left.exists()))
        // Without a mark the logger is the owner's.
        run(gone.recover(logger.path))
        assertEquals(1, calls.readLines().size)
        folder.deleteRecursively()
    }

    @Test
    fun aRunStartedAgainKeepsItsLoggerWhileTheLastOneIsCleanedUp() {
        val folder = File.createTempFile("guard", "").apply { delete(); mkdir() }
        val calls = File(folder, "calls").apply { writeText("") }
        val logger = File(folder, "logger").apply { writeText("#!/bin/sh\necho \"$@\" >> $calls\n"); setExecutable(true) }
        val logs = File(folder, "modem").apply { mkdir() }
        val proc = File(folder, "proc").apply { mkdir() }
        val mark = File(folder, "mark")
        fun run(script: String) = assertEquals(0, ProcessBuilder("/bin/sh", "-c", script).start().waitFor())
        fun guard(pid: Int) = LoggerGuard(mark.path, pid, logs.path, proc.path)
        val before = File(logs, "md_1.log").apply { writeText("a") }
        run(guard(101).arm(logger.path))
        run(guard(101).made(before.path))
        // The app was killed and is there again, with a mark and a log of its own, before the first one's process looks.
        val now = File(logs, "md_2.log")
        run(guard(202).arm(logger.path))
        File(proc, "202").mkdir()
        now.writeText("b")
        now.setLastModified(System.currentTimeMillis() + 5_000)
        run(guard(202).made(now.path))
        run(guard(101).waiting(logger.path))
        assertEquals("", calls.readText())
        assertEquals(listOf(false, true, false, true), listOf(before.exists(), now.exists(), File(folder, "mark.101").exists(), File(folder, "mark.202").exists()))
        // Its own end: the logger off, its files gone.
        File(proc, "202").delete()
        run(guard(202).waiting(logger.path))
        assertEquals("setlog modem off", calls.readText().trim())
        assertEquals(listOf(false, false), listOf(now.exists(), File(folder, "mark.202").exists()))
        folder.deleteRecursively()
    }
}
