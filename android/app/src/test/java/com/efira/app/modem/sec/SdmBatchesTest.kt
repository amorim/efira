package com.efira.app.modem.sec

import com.efira.app.modem.Blocked
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rounds over a helper whose log moves on with each write of the logger. */
class SdmBatchesTest {
    /** [ends]: the moments the writes so far ended at; the helper keeps the whole seconds between, numbered. */
    private class Helper(var ends: List<Long> = emptyList()) {
        val asked = ArrayList<JSONObject>()

        fun ask(body: JSONObject): JSONObject {
            asked += JSONObject(body.toString())
            val now = ends.lastOrNull() ?: 0
            if (body.getString("cmd") == "past") {
                val first = ends.firstOrNull() ?: 0
                val seconds = (first / 1_000 + 1..now / 1_000).map { it * 1_000 }.filter { it < now }
                val told = seconds.mapIndexed { k, at -> JSONObject().put("now", at).put("number", k + 1L) }
                return JSONObject().put("past", JSONArray(told.filter { it.getLong("number") > body.getLong("since") }))
            }
            return if (now > 0 && body.optLong("unless") == now) JSONObject().put("now", now).put("same", true) else JSONObject().put("now", now)
        }
    }

    private val some = Reading.Cells(RadioSnapshot(SourceKind.SHANNON, 0, emptyList()), held = true)
    private fun SdmBatches.Round.moments() = past.map { it.getLong("now") }

    @Test
    fun everyMomentOnceAndNothingAgainBetweenTwoWrites() {
        val helper = Helper()
        val batches = SdmBatches(helper::ask)
        assertFalse(batches.round().stands)
        // Asked for before the first write too: only then does the helper keep that write's.
        assertEquals("past", helper.asked.last().getString("cmd"))
        helper.ends = listOf(100_500, 103_700)
        assertEquals(listOf(101_000L, 102_000L, 103_000L), batches.round().moments())
        batches.shown = some
        assertTrue(batches.round().stands)
        assertTrue(batches.round(900).stands)
        assertEquals(103_700, helper.asked.last().getLong("unless"))
        assertEquals(900, helper.asked.last().getLong("wait"))
        assertEquals(setOf(500L), helper.asked.filter { it.getString("cmd") == "past" }.map { it.getLong("step") }.toSet())
        helper.ends += 106_900
        assertEquals(listOf(104_000L, 105_000L, 106_000L), batches.round(900).moments())
    }

    @Test
    fun momentsReadAfterTheStateWaitForTheNextRound() {
        val helper = Helper(listOf(100_500, 102_500))
        val batches = SdmBatches { body ->
            // The next write comes between the two requests.
            helper.ask(body).also { if (body.getString("cmd") == "state" && helper.ends.size == 2) helper.ends += 104_500 }
        }
        assertEquals(listOf(101_000L, 102_000L), batches.round().moments())
        batches.shown = some
        assertEquals(listOf(103_000L, 104_000L), batches.round().moments())
    }

    @Test
    fun withoutAReadingTheItemsAreAskedForAgain() {
        val helper = Helper(listOf(100_500))
        val batches = SdmBatches(helper::ask)
        batches.round()
        assertFalse(batches.round(900).stands)
        assertFalse(helper.asked.any { it.has("unless") || it.has("wait") })
    }

    @Test
    fun aNewHelperNumbersFromTheBeginning() {
        val helper = Helper(listOf(100_500, 103_700))
        val batches = SdmBatches(helper::ask)
        batches.round()
        batches.shown = some
        batches.forget()
        helper.ends = listOf(200_500, 202_500)
        assertEquals(listOf(201_000L, 202_000L), batches.round().moments())
    }

    private fun cells(at: Long, held: Boolean = false) = Reading.Cells(RadioSnapshot(SourceKind.SHANNON, at, emptyList()), held = held)
    private fun phone(at: Long) = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, at, emptyList()))
    private fun List<Reading>.told() = map { (it as Reading.Cells).snapshot.let { shot -> shot.source to shot.takenAt } }

    /** As the source collects it: a round blocks its thread while it waits, the readings beside come on another. */
    private fun Flow<Reading>.shown(round: () -> Reading?) = withLog { round() }.flowOn(Dispatchers.IO)
    private fun <T> inTime(block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(10_000, block) }

    @Test
    fun theWritesSetThePaceNotTheReadingsBeside() {
        // A write every 40 ms beside a reading of Android's every 300 ms: each is passed on, none of Android's.
        var writes = 0L
        val base = flow { while (true) { emit(phone(0)); delay(300) } }
        val shown = inTime { base.shown { Thread.sleep(40); cells(++writes) }.take(20).toList() }
        assertEquals((1L..20L).map { SourceKind.SHANNON to it }, shown.told())
    }

    @Test
    fun withoutTheLogTheReadingsBesideComeEachOnce() {
        var rounds = 0
        val base = flow { for (at in 1L..4L) { emit(phone(at)); delay(100) } }
        // The third round finds the log, the fourth does not.
        val shown = inTime { base.shown { if (++rounds == 3) cells(100) else null }.toList() }.told()
        assertEquals(listOf(SourceKind.ANDROID to 1L, SourceKind.ANDROID to 2L, SourceKind.SHANNON to 100L), shown.take(3))
        assertEquals(SourceKind.ANDROID to 4L, shown.last())
        assertTrue("$rounds", rounds in 4..5)
    }

    @Test
    fun aStopOfTheLogsDoesNotSpin() {
        var rounds = 0
        val base = flow { repeat(3) { emit(phone(it.toLong())); delay(100) } }
        inTime { base.shown { rounds++; Reading.Stopped(Blocked.NO_SIM) }.collect() }
        assertEquals(3, rounds)
    }

    @Test
    fun aFailureOfTheReadingsBesideEndsBoth() {
        val base = flow<Reading> { emit(phone(1)); delay(50); throw IllegalStateException("gone") }
        assertEquals("gone", assertThrows(IllegalStateException::class.java) { inTime { base.shown { Thread.sleep(10); cells(1) }.collect() } }.message)
    }

    @Test
    fun aReportSeenTwiceOnTheLogsClockIsOne() {
        // NR MAC throughput, 0xF1 13: the same report in two moments of the log a second apart is not a second one.
        val key = SdmRaw.key(0x81, 13)
        val reports = SdmLastReports()
        reports.add(0, mapOf(key to SdmItem(200, byteArrayOf(1))), 10_000)
        assertEquals(setOf(key), reports.add(0, mapOf(key to SdmItem(1_200, byteArrayOf(1))), 11_000).keys)
        assertEquals(2, reports.add(0, mapOf(key to SdmItem(200, byteArrayOf(2))), 11_000).size)
    }
}
