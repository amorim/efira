package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.hexToBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two SIMs that hand the data connection to each other, on 5G beside LTE (seen on a Dimensity 800U). The records are a
 * Dimensity 8400's, given to one protocol stack or the other.
 */
class MtkTwoSimsTest {
    private val lteFirst = "11dc0000180a017029e601704cfe0a0fa201d2cd083e0100f42400102e9b6003fff3f3f39aff9aff97ffa5ffa5ffa2ff0a0a0800b5ffb9ffff7fff7f0000ffff8eff8eff8eff00008eff8eff8cff99ff99ff95fff3f3f300a6ffa6ffa2ff0a0a09008eff8eff8cff99ff99ff95fff3f3f300a5ffa5ffa2ff0a0a090034936003fff4f4f49aff9aff97ffa4ffa4ffa1ff0a0a0900adffafffff7fff7f0000ffff8dff8dff8cff00008cff8cff8cff99ff99ff95fffafaf7009fff9fff9dff0c0c09008cff8cff8bff97ff97ff95fff4f4f300a3ffa3ffa2ff0a0a0900"
    private val lteSecond = "113c0000280a01703946017004df9b6e8201fe5203ef00000b02000844452203b2ffb2ffaefff4f4f400bdffbdffb8ff282828000000000000000000"
    private val nr598 = "114c0000180a01902956019031d2080fa201a7d8065602000eb0c500010000009a170000020100009bff9bff99ff0000f5f4f500a7ffa7ffa5ff0000070407009bff99ffa7ffa5fff4f50407"

    private fun measured(hex: String, stack: Int, newest: Long, every: Long, count: Int = 6) = (0 until count).map { k ->
        MtkNr.record(newest + k * every, hexToBytes(hex))!!.let { MtkNr.Record(it.code, it.ageMs, it.body, stack, it.timeMs) }
    }

    private fun file(name: String, stack: Int) = javaClass.getResourceAsStream("/mtk/$name")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line -> line.split(' ').let { (age, hex) -> MtkNr.record(age.toLong(), hexToBytes(hex))!! } }.map { MtkNr.Record(it.code, it.ageMs, it.body, stack, it.timeMs) }

    private fun anchor(mnc: String, pci: Int, arfcn: Int) = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "250", mnc = mnc, pci = pci, arfcn = arfcn)

    private fun leg(mnc: String?, pci: Int?, arfcn: Int?) = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, mcc = mnc?.let { "250" }, mnc = mnc, pci = pci, arfcn = arfcn, rsrp = -88.0)

    private fun sim(slot: Int, mode: NetworkMode, vararg cells: RadioCell) = SimRadio(slot + 1, slot, "SIM", mode, cells.toList())

    private fun told(records: List<MtkNr.Record>, vararg sims: SimRadio, heard: Map<Int, MtkNr.Heard> = emptyMap(), seen: MutableMap<Int, MtkNr.Measurings>? = null, now: Long = 60_000) =
        MediatekSource.withRecords(Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, sims.toList())), records, heard = heard, measured = seen, now = now).snapshot.sims

    private fun SimRadio.serving() = cells.filter { it.role != CellRole.NEIGHBOUR }.joinToString { "${it.rat} ${it.arfcn}/${it.pci}" }

    @Test
    fun aStackKeepsItsSimWithoutAndroidsCells() {
        val first = measured(lteFirst, 1, 50, 100)
        val second = measured(lteSecond, 2, 50, 100)
        // SIM 2 registers anew: Android has no cells on it yet, and LTE on SIM 1. Either stack's records may come first.
        for (records in listOf(first + second, second + first)) {
            val sims = told(records, sim(0, NetworkMode.LTE, anchor("01", 318, 9460)), sim(1, NetworkMode.NONE))
            assertEquals(listOf("LTE 9460/318", "LTE 523/239"), sims.map { it.serving() })
        }
        // Stack 2's alone, stack 1 silent for the moment: still SIM 2's.
        val alone = told(second, sim(0, NetworkMode.LTE, anchor("01", 318, 9460)), sim(1, NetworkMode.NONE))
        assertEquals(listOf("LTE 9460/318", "LTE 523/239"), alone.map { it.serving() })
        assertEquals(null, alone.first().diag)
    }

    @Test
    fun aStackWithoutItsSlotTakesNoOtherStacksSim() {
        val first = measured(lteFirst, 1, 50, 100)
        val second = measured(lteSecond, 2, 50, 100)
        // Android lists only the SIM in the second slot; the first stack camps on a cell without a SIM.
        for (records in listOf(first + second, second + first)) {
            assertEquals("LTE 523/239", told(records, sim(1, NetworkMode.LTE, anchor("99", 239, 523))).single().serving())
        }
        // With no other stack there the only SIM is its.
        assertEquals("LTE 9460/318", told(first, sim(1, NetworkMode.LTE, anchor("99", 239, 523))).single().serving())
    }

    @Test
    fun theLegIsListedOnceUnderItsOwnNetwork() {
        val records = measured(lteFirst, 1, 50, 100) + measured(nr598, 1, 100, 400)
        val other = sim(1, NetworkMode.LTE, anchor("99", 239, 523))
        fun legs(vararg android: RadioCell) = told(records, sim(0, NetworkMode.NR_NSA, anchor("01", 318, 9460), *android), other).first().cells.filter { it.rat == Rat.NR && it.role == CellRole.SECONDARY }
        // Android's leg by its levels alone.
        assertEquals(listOf(598 to 372750), legs(leg("01", null, null)).map { it.pci to it.arfcn })
        // Android's leg with the network of the other SIM; its own network, and one of neither SIM, stay.
        assertEquals(listOf(null, "01", "20"), listOf("99", "01", "20").map { legs(leg(it, 598, 372750)).single().mnc })
    }

    @Test
    fun aPausedLegIsNotStandalone() {
        val android = sim(0, NetworkMode.NR_NSA, anchor("01", 318, 9460), leg(null, 598, 372750))
        fun after(anchor: Long, leg: Long, heard: MtkNr.Heard? = null) =
            told(measured(lteFirst, 1, anchor, 100) + measured(nr598, 1, leg, 200), android, heard = listOfNotNull(heard?.let { 1 to it }).toMap()).single()
        // Both stopped while the other SIM has the radio: the anchor's last measurement is stale, the leg's is not.
        val paused = after(2_100, 1_800)
        assertEquals(NetworkMode.NR_NSA, paused.mode)
        assertEquals("LTE 9460/318, NR 372750/598", paused.serving())
        assertEquals(NetworkMode.NR_NSA, after(2_100, 1_300).mode)
        // Round by round, the older measurements gone from the records.
        val seen = HashMap<Int, MtkNr.Measurings>()
        told(measured(lteFirst, 1, 100, 100) + measured(nr598, 1, 100, 100), android, seen = seen, now = 58_000)
        assertEquals(NetworkMode.NR_NSA, told(measured(nr598, 1, 1_500, 100, count = 5), android, seen = seen, now = 60_050).single().mode)
        // The NR cell goes on alone, or was first measured after LTE: standalone.
        assertEquals(NetworkMode.NR_SA, after(2_100, 100).mode)
        assertEquals("NR 372750/598", after(2_100, 100).serving())
        assertEquals(NetworkMode.NR_SA, told(measured(lteFirst, 1, 2_600, 100) + measured(nr598, 1, 1_700, 200, count = 2), android).single().mode)
        // Unless RRC says it is the leg of an LTE cell (states 9 and 10); connected on NR itself (4) it is not.
        fun state(value: Int) = MtkNr.Heard().also { it.on(MtkIcdLayouts.NR_RRC_STATE, byteArrayOf(8, value.toByte(), 0, 0), 0) }
        assertEquals(listOf(NetworkMode.NR_NSA, NetworkMode.NR_NSA, NetworkMode.NR_SA), listOf(9, 10, 4).map { after(2_100, 100, state(it)).mode })
        assertTrue(state(9).endc)
        assertFalse(state(4).endc)
    }

    @Test
    fun theOtherSimsSchedulingIsLeftOut() {
        // Stack 1 measures 652 as its leg, with a second's scheduling counted on 598 …
        val own = file("dimensity8400_beams.txt", 1)
        val counted = file("dimensity8400_nr.txt", 1).filter { it.code == MtkIcdLayouts.NR_DCI || it.code == MtkNrLayouts.DCI || it.code == MtkIcdLayouts.NR_PUSCH_STATS }
        assertTrue(counted.isNotEmpty())
        val sims = arrayOf(sim(0, NetworkMode.NR_NSA, anchor("01", 318, 9460)), sim(1, NetworkMode.NR_NSA, anchor("99", 239, 523)))
        fun first(records: List<MtkNr.Record>) = told(measured(lteFirst, 1, 50, 100) + records, *sims).first().diag!!.nr.first().let { it.pci to it.arfcn }
        // … which the other SIM's stack served up to three seconds ago: the counts are the other SIM's.
        assertEquals(652 to 641760L, first(own + counted + measured(lteSecond, 2, 50, 100) + measured(nr598, 2, 3_000, 200)))
        // Served by no other SIM, it is this SIM's own cell, named by its grants before it is measured.
        assertEquals(598, first(own + counted).first)
        // Served by both SIMs, it is this SIM's too.
        assertEquals(598 to 372750L, first(own + counted + measured(nr598, 1, 100, 200) + measured(nr598, 2, 100, 200)))
    }
}
