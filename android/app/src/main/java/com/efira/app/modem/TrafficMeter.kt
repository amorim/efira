package com.efira.app.modem

/**
 * Mobile data rate from Android's byte counters. From Android 15 on they may come from a cache up to a second old
 * (TrafficStats' rate limit), so of two close readings one can see no traffic and the next that of both. A counter that
 * stands still for less than [staleMs] is therefore no news; one that moves is counted over [spanMs] or more.
 */
internal class TrafficMeter(private val staleMs: Long, private val spanMs: Long) {
    private class Sample(val at: Long, val rx: Long, val tx: Long)

    /** Oldest first; the rate is counted from the first to the last. */
    private val samples = ArrayDeque<Sample>()
    private var last: Pair<Int, Int>? = null

    /** kbit/s down and up as of [at] (ms); null until counted for [LEAST_MS], or without counters (negative). */
    fun rate(at: Long, rx: Long, tx: Long): Pair<Int, Int>? {
        val before = samples.lastOrNull()
        if (rx < 0 || tx < 0) {
            clear()
            return null
        }
        if (before != null && (at < before.at || rx < before.rx || tx < before.tx)) clear()
        if (before != null && rx == before.rx && tx == before.tx && samples.isNotEmpty()) {
            if (at - before.at < staleMs) return last
            samples.clear()
            last = 0 to 0
        }
        samples += Sample(at, rx, tx)
        // From the youngest sample old enough, but not from before a pause in the readings.
        while (samples.size > 2) {
            val second = samples[1]
            val paused = second.at - samples.first().at > 2 * spanMs
            if (at - second.at < if (paused) LEAST_MS else spanMs) break
            samples.removeFirst()
        }
        val base = samples.first()
        if (at - base.at < LEAST_MS) return last
        val seconds = (at - base.at) / 1000.0
        return (((rx - base.rx) * 8 / 1000.0 / seconds).toInt() to ((tx - base.tx) * 8 / 1000.0 / seconds).toInt()).also { last = it }
    }

    fun clear() {
        samples.clear()
        last = null
    }

    companion object {
        /** A shorter time says little of a rate. */
        private const val LEAST_MS = 1_000L

        /** For a phone of Android version [sdk]: the cache, of 1 s, came with Android 15. */
        fun forAndroid(sdk: Int): TrafficMeter = if (sdk >= 35) TrafficMeter(staleMs = 1_100, spanMs = 2_500) else TrafficMeter(staleMs = 0, spanMs = 1_000)
    }
}
