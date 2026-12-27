package com.efira.app.modem.mtk

import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rounds a second apart over a helper whose log moves on every 2.7 s, told 2.3 s late. */
class LogBatchesTest {
    /** A helper whose records are the moment they are of; [ends] are the moments its batches end at, each there [late] ms after. */
    private class Helper(val ends: List<Long>, val late: Long = 0) {
        var clock = 0L
        val asked = ArrayList<JSONObject>()

        fun ask(body: JSONObject): JSONObject {
            asked += JSONObject(body.toString())
            val now = ends.last { it + late <= clock }
            fun told(at: Long, number: Long = 0) = JSONObject().put("now", at).put("number", number).put("records", JSONArray().put(at))
            return when {
                body.getString("cmd") == "past" -> {
                    val seconds = ends.filter { it + late <= clock }.zipWithNext().flatMap { (a, b) -> generateSequence(a + body.getLong("step")) { it + body.getLong("step") }.takeWhile { it < b } }
                    JSONObject().put("past", JSONArray(seconds.mapIndexed { k, at -> told(at, k + 1L) }.filter { it.getLong("number") > body.getLong("since") }))
                }
                body.getString("cmd") == "await" -> {
                    // The clock goes on while it waits.
                    val next = ends.firstOrNull { it > body.getLong("unless") }?.let { maxOf(it + late, clock) }?.takeIf { it <= clock + body.getLong("wait") }
                    clock = next ?: (clock + body.getLong("wait"))
                    JSONObject().put("came", next != null)
                }
                body.optLong("unless") == now -> JSONObject().put("now", now).put("same", true)
                else -> told(now)
            }
        }
    }

    private fun android(at: Long) = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, at, listOf(SimRadio(1, 0, "at $at", NetworkMode.LTE, emptyList()))))

    /** The stats line stands for the figures, the SIM's name for what Android said. */
    private fun put(reading: Reading.Cells, reply: JSONObject) = reading.copy(stats = mapOf(0 to "of ${reply.getJSONArray("records").getLong(0)}"))

    @Test
    fun everySecondOnce() {
        val helper = Helper(listOf(1_000_000, 1_002_700, 1_005_400), late = 2_300)
        val batches = LogBatches(helper::ask) { 1_000 }
        val rounds = (0..6).map { k ->
            helper.clock = 1_002_400L + k * 1_000
            batches.round(android(helper.clock), JSONObject().put("cmd", "records"), ::put)
        }
        fun Reading.Cells.told() = "${snapshot.takenAt - 1_000_000} ${stats[0]!!.removePrefix("of 100")} ${snapshot.sims[0].carrier.removePrefix("at 100")}"
        // On the screen always the newest there is, with what Android says now; none of it goes into the log as of now.
        assertEquals(listOf("0000", "0000", "0000", "2700", "2700", "2700", "5400"), rounds.map { it.stats[0]!!.removePrefix("of 100") })
        assertEquals((0..6).map { 1_002_400L + it * 1_000 }, rounds.map { it.snapshot.takenAt })
        assertTrue(rounds.all { it.held })
        // Into the log: every second and the batch's end, at their own time, with what Android said about then.
        assertEquals(listOf("0 0000 2400"), rounds[0].past.map { it.told() })
        assertEquals(listOf("1000 1000 2400", "2000 2000 2400", "2700 2700 2400"), rounds[3].past.map { it.told() })
        assertEquals(listOf("3700 3700 3400", "4700 4700 4400", "5400 5400 5400"), rounds[6].past.map { it.told() })
        assertTrue(listOf(1, 2, 4, 5).all { rounds[it].past.isEmpty() })
        // Records are not carried over again while nothing has come.
        assertEquals(listOf(1_000_000L, 1_000_000L), helper.asked.filter { it.getString("cmd") == "records" }.subList(1, 3).map { it.getLong("unless") })
    }

    @Test
    fun theNextBatchIsNotLeftToWait() {
        val helper = Helper(listOf(1_000_000, 1_002_500), late = 2_300)
        val batches = LogBatches(helper::ask) { 1_000 }
        helper.clock = 1_002_400
        assertEquals(false, batches.comes(900))
        fun round() = batches.round(android(helper.clock), JSONObject().put("cmd", "records"), ::put)
        round()
        // Nothing within that time; then as soon as it is there.
        assertEquals(false, batches.comes(900))
        assertEquals(1_003_300L, helper.clock)
        assertEquals(false, batches.comes(0))
        helper.clock = 1_004_400
        assertEquals(true, batches.comes(900))
        assertEquals(1_004_800L, helper.clock)
        assertEquals(listOf(1_001_000L, 1_002_000L, 1_002_500L), round().past.map { it.snapshot.takenAt })
    }

    /** Without the time of a flush a batch ends as it is read, which may be after Android's reading was taken. */
    @Test
    fun theScreenIsNotBeforeTheBatch() {
        val helper = Helper(listOf(1_000_000, 1_002_500)).also { it.clock = 1_002_500 }
        val round = LogBatches(helper::ask) { 1_000 }.round(android(1_002_450), JSONObject().put("cmd", "records"), ::put)
        assertEquals(1_002_501L, round.snapshot.takenAt)
        assertTrue(round.past.all { it.snapshot.takenAt < round.snapshot.takenAt })
    }

    @Test
    fun aNewHelperCountsAnew() {
        val batches = LogBatches(Helper(listOf(1_000_000)).also { it.clock = 1_000_200 }::ask) { 1_000 }
        batches.round(android(1_000_200), JSONObject().put("cmd", "records"), ::put)
        batches.forget()
        val again = batches.round(android(1_001_200), JSONObject().put("cmd", "records"), ::put)
        assertEquals(listOf(1_000_000L), again.past.map { it.snapshot.takenAt })
        assertNull(batches.round(android(1_002_200), JSONObject().put("cmd", "records"), ::put).past.firstOrNull())
    }
}
