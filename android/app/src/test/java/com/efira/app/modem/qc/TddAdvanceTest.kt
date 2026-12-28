package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RachAccess
import com.efira.app.modem.RachAttempt
import com.efira.app.modem.RachResult
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.AnonymousLog
import com.efira.app.modem.log.CellsRecord
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

class TddAdvanceTest {
    private val kept = ArrayList<Int>()
    private var advance = TddAdvance { kept += it }
    private val accesses = ArrayList<RachAccess>()

    /** 38950 is B40's, 1300 B3's. */
    private fun reading(at: Long, ta: Int?, arfcn: Int = 38950, pci: Int = 7, source: SourceKind = SourceKind.QUALCOMM): Reading.Cells {
        val cell = RadioCell(Rat.LTE, CellRole.PRIMARY, "001", "01", 10, 256, pci, arfcn, timingAdvance = ta)
        return Reading.Cells(RadioSnapshot(source, at, listOf(SimRadio(1, 0, "", NetworkMode.LTE, listOf(cell)))))
    }

    /** The primary cell shown after this reading, the next in order. */
    private fun shown(at: Long, ta: Int?, arfcn: Int = 38950, pci: Int = 7, source: SourceKind = SourceKind.QUALCOMM): RadioCell {
        val given = reading(at, ta, arfcn, pci, source)
        return TddAdvance.with(given, advance.on(given) { slot -> if (slot == 0) accesses.filter { it.at <= at } else emptyList() }).snapshot.sims.single().primary!!
    }

    private fun access(at: Long, ta: Int?, result: RachResult? = RachResult.SUCCESS) {
        accesses += RachAccess(at, null, null, null, null, listOf(RachAttempt(timingAdvance = ta, result = result)))
    }

    @Test
    fun thePartIsTakenOffOnceAnAccessShowsIt() {
        val before = shown(0, 45)
        assertEquals(45, before.timingAdvance)
        assertTrue(before.advanceUnsure)
        assertNull("no distance from it", before.timingAdvanceMetres(78.12))
        access(1_000, 5)
        assertTrue("too soon: the reading may be from before the access", shown(1_500, 45).advanceUnsure)
        val after = shown(2_500, 45)
        assertEquals(6, after.timingAdvance)
        assertFalse(after.advanceUnsure)
        assertEquals(6 * 78.12, after.timingAdvanceMetres(78.12)!!, 1e-9)
        // It goes on being the phone's: on other cells, and without another access.
        assertEquals(20, shown(60_000, 59, arfcn = 40000, pci = 9).timingAdvance)
        assertEquals("20 µs, the part in whole ones", 0, shown(61_000, 38, arfcn = 40000, pci = 9).timingAdvance)
        assertNull("less than the part is not of this cell", shown(62_000, 4, arfcn = 40000, pci = 9).timingAdvance)
        assertEquals(listOf(1), kept)
    }

    @Test
    fun aModemWithoutThePartIsLeftAlone() {
        val near = shown(0, 4)
        assertEquals("the part cannot be in it", 4 to false, near.timingAdvance to near.advanceUnsure)
        access(1_000, 44)
        assertTrue(shown(1_200, 45).advanceUnsure)
        val far = shown(2_500, 45)
        assertEquals(45 to false, far.timingAdvance to far.advanceUnsure)
        assertEquals(-1, advance.balance)
    }

    @Test
    fun fddAndOtherModemsAreNotTouched() {
        advance = TddAdvance(3)
        assertEquals(45 to false, shown(0, 45, arfcn = 1300).let { it.timingAdvance to it.advanceUnsure })
        assertEquals(45 to false, shown(0, 45, source = SourceKind.MEDIATEK).let { it.timingAdvance to it.advanceUnsure })
        assertEquals(45 to false, shown(0, 45, source = SourceKind.ANDROID).let { it.timingAdvance to it.advanceUnsure })
        assertNull(shown(0, null).timingAdvance)
        advance = TddAdvance()
        shown(0, 45, arfcn = 1300)
        access(1_000, 6)
        shown(2_500, 45, arfcn = 1300)
        assertEquals(0, advance.balance)
    }

    @Test
    fun onlyAnAccessSurelyOfThisCellTells() {
        // At a move the access may be either cell's.
        shown(0, 45)
        access(1_000, 6)
        shown(2_500, 45, pci = 8)
        assertEquals(0, advance.balance)
        // Long ago, failed, without an advance, or neither equal nor the part apart.
        access(3_000, 6)
        shown(10_000, 45, pci = 8)
        access(11_000, 6, RachResult.CONTENTION_LOST)
        shown(12_500, 45, pci = 8)
        access(13_000, null)
        shown(14_500, 45, pci = 8)
        access(15_000, 20)
        shown(16_500, 45, pci = 8)
        assertEquals(0, advance.balance)
        access(17_000, 6)
        shown(18_500, 45, pci = 8)
        assertEquals(1, advance.balance)
    }

    @Test
    fun anAccessCountsOnceAndOthersMayOverrule() {
        shown(0, 45)
        access(1_000, 6)
        for (at in 2_000L..6_000L step 500) shown(at, 45)
        assertEquals(1, advance.balance)
        access(20_000, 45)
        assertTrue("one against one: not known", shown(21_500, 45).advanceUnsure)
        access(30_000, 45)
        assertFalse(shown(31_500, 45).advanceUnsure)
        for (more in 4..12L) {
            access(more * 10_000, 45)
            shown(more * 10_000 + 1_500, 45)
        }
        assertEquals(-3, advance.balance)
        assertEquals("kept as it changes", listOf(1, 0, -1, -2, -3), kept)
    }

    /** 0xB168 version 1 with this advance. */
    private fun answer(at: Long, ta: Int): QcLogRaw {
        val payload = ByteArray(12)
        payload[0] = 1
        payload[6] = (ta and 0xFF).toByte()
        payload[7] = (ta shr 8).toByte()
        payload[8] = 1
        payload[9] = 0x34
        return QcLogRaw(at, at, 1, RachLogs.ML1_MSG2, payload)
    }

    @Test
    fun aSessionShowsAndReplaysItAlike() {
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val file = File(Files.createTempDirectory("tdd-advance").toFile().apply { deleteOnExit() }, "live.mlog")
        val meta = LogMeta(10_000, "test", "Maker Model", 34, "Europe/Berlin")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder, null, advance), SdmState())
        fun add(at: Long, ta: Int): RadioCell = reading(at, ta).let { (live.addReading(CellsRecord(it.snapshot), it) as Reading.Cells).snapshot.sims.single().primary!! }
        assertTrue(add(10_000, 45).advanceUnsure)
        live.addSignals(listOf(answer(11_000, 5)))
        assertEquals(6, add(12_500, 45).timingAdvance)
        assertEquals(8, add(13_500, 47).timingAdvance)
        fun ModemSession.cell(at: Long) = (view(at).reading as Reading.Cells).snapshot.sims.single().primary!!
        fun check(session: ModemSession) {
            assertEquals(45 to true, session.cell(10_000).let { it.timingAdvance to it.advanceUnsure })
            assertEquals(6 to false, session.cell(12_500).let { it.timingAdvance to it.advanceUnsure })
            assertEquals(8, session.cell(13_500).timingAdvance)
            // What the map takes its distances from.
            assertEquals(listOf(null, 6, 8), session.samplesUpTo(0).map { it.ta })
        }
        check(live)
        live.close()
        check(ModemSession.load(file, decoder))
        // An anonymous copy keeps the modem's advance and the access: read back, it tells the same.
        val copy = File(file.parentFile, "anonymous.mlog")
        AnonymousLog.make(file, copy, decoder, Random(7))
        assertEquals(listOf(null, 6, 8), ModemSession.load(copy, decoder).samplesUpTo(0).map { it.ta })
        // The next session of this phone knows from the start.
        val next = ModemSession.live(File(file.parentFile, "next.mlog"), meta, ModemProcessor(decoder, null, TddAdvance(kept.last())), SdmState())
        val first = reading(20_000, 45)
        assertEquals(6, (next.addReading(CellsRecord(first.snapshot), first) as Reading.Cells).snapshot.sims.single().primary!!.timingAdvance)
        assertEquals(6, next.cell(20_000).timingAdvance)
        next.close()
    }
}
