package com.efira.app.modem.shizuku

import com.efira.app.modem.Blocked
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Readings with the modem's log read beside Android: by the log's news, at the rate chosen. */
class LogPaceTest {
    private fun cells(at: Long) = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, at, emptyList()))

    private fun times(readings: List<Reading>) = readings.map { (it as Reading.Cells).snapshot.takenAt }

    /** Android's reading at once and then every [every] ms, [count] in all, the news every 20 ms meanwhile. */
    private fun run(rate: Long, live: Boolean, count: Int = 3, every: Long = 400): List<Reading> = runBlocking {
        val news = Channel<Unit>(Channel.CONFLATED)
        val writer = launch { while (true) { delay(20); news.trySend(Unit) } }
        val base: Flow<Reading> = flow { repeat(count) { emit(cells(System.currentTimeMillis())); delay(every) } }
        base.pacedByLog(news, { rate }, { live }) { it }.toList().also { writer.cancel() }
    }

    @Test
    fun withoutTheLogAndroidsReadingsAsTheyCome() = assertEquals(3, run(rate = 50, live = false).size)

    @Test
    fun withTheLogAReadingAtEachNewsButNotOftenerThanChosen() {
        val times = times(run(rate = 100, live = true))
        assertTrue("${times.size}", times.size in 7..13)
        assertTrue(times.zipWithNext().all { (a, b) -> b - a >= 95 })
    }

    @Test
    fun aReadingIsNeverOlderThanTheLast() {
        val times = times(run(rate = 30, live = true, count = 6, every = 70))
        assertEquals(times.sorted(), times)
    }

    @Test
    fun aStopIsShownAtOnceAndNothingAfterIt() = runBlocking {
        val news = Channel<Unit>(Channel.CONFLATED)
        val base: Flow<Reading> = flow { emit(cells(1)); emit(Reading.Stopped(Blocked.PERMISSION)); news.trySend(Unit); delay(100) }
        val shown = base.pacedByLog(news, { 10 }, { true }) { it }.toList()
        assertEquals(Reading.Stopped(Blocked.PERMISSION), shown.last())
    }
}
