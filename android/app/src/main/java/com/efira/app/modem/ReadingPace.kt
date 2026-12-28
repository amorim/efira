package com.efira.app.modem

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * How far apart new figures come, whatever interval is asked for: a phone's own logger writes at a pace of its own, which differs
 * between makers and between idle and traffic (0.1 s to 3 s), and some modems answer slower than asked.
 */
internal class ReadingPace(private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) {
    private val gaps = ArrayDeque<Long>()
    private var last = 0L
    private val step = MutableStateFlow<Long?>(null)

    /** The usual gap of late, ms to the nearest 100; null until there are enough of them. */
    val stepMs: StateFlow<Long?> = step.asStateFlow()

    fun saw(reading: Reading) {
        // One that repeats earlier figures is no new one.
        if (reading is Reading.Cells && reading.held) return
        val now = clock()
        val gap = now - last
        if (reading !is Reading.Cells || last == 0L || gap > PAUSE_MS) gaps.clear() else gaps.addLast(gap)
        last = if (reading is Reading.Cells) now else 0
        while (gaps.size > KEPT) gaps.removeFirst()
        step.value = if (gaps.size < ENOUGH) null else (gaps.sorted()[gaps.size / 2] + 50) / 100 * 100
    }

    companion object {
        private const val KEPT = 15
        private const val ENOUGH = 7

        /** Longer without anything new: reading had stopped. */
        private const val PAUSE_MS = 15_000L

        /** Whether figures [step] apart are too slow for the interval [asked]: a round takes its time, so a little more is as asked. */
        fun lags(step: Long?, asked: Long): Boolean = step != null && step * 10 > asked * 14
    }
}
