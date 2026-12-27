package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The mobile data rate from byte counters: over Android 15's cache, across pauses, resets and phones without counters. */
class TrafficMeterTest {
    private companion object {
        /** Gaps between a Galaxy's readings, ms: a menu screen brings one forward. */
        val GAPS = listOf(1_315, 1_663, 409, 1_188, 1_373, 365, 1_191, 1_388, 686, 855, 1_664, 530, 725, 1_782, 1_419, 600, 1_076, 1_289, 1_650, 730, 827, 869, 478, 1_727)
        const val BYTES_PER_MS = 16_250L // 130 Mbit/s
    }

    /** [bytes] at a moment as Android 15 gives them: one value for a second, whoever asked first ([others]: another app's polling). */
    private class Cached(val bytes: (Long) -> Long, val others: Long? = null) {
        private var at = -10_000L
        private var asked = 0L

        fun read(now: Long): Long {
            others?.let { every ->
                while (asked <= now) {
                    if (asked - at >= 1_000) at = asked
                    asked += every
                }
            }
            if (now - at >= 1_000) at = now
            return bytes(at)
        }
    }

    private fun steady(counter: Cached): List<Int> {
        val meter = TrafficMeter.forAndroid(35)
        var now = 100_000L
        return GAPS.mapNotNull { gap ->
            now += gap
            meter.rate(now, counter.read(now), 0L)?.first
        }
    }

    @Test
    fun aCachedCounterGivesASteadyRate() {
        val alone = steady(Cached({ it * BYTES_PER_MS }))
        assertTrue(alone.size >= GAPS.size - 2)
        assertTrue("$alone", alone.all { it in 129_000..131_000 })
        // Another app keeps the cache warm, so a value may be up to a second old when it is new here.
        val shared = steady(Cached({ it * BYTES_PER_MS }, others = 700))
        assertTrue("$shared", shared.all { it in 80_000..190_000 })
    }

    @Test
    fun theEndAndTheStartOfTrafficAreSeenWithinSeconds() {
        val meter = TrafficMeter.forAndroid(35)
        val counter = Cached({ (minOf(it, 110_000L) + maxOf(0, it - 120_000L)) * BYTES_PER_MS })
        val rates = (100_000L..124_000L step 1_100).associateWith { now -> meter.rate(now, counter.read(now), 0L)?.first ?: -1 }
        assertEquals(130_000, rates.getValue(108_800))
        assertTrue("$rates", rates.filterKeys { it in 113_000..120_000 }.values.all { it == 0 })
        assertTrue("$rates", rates.filterKeys { it >= 122_500 }.values.all { it > 80_000 })
    }

    @Test
    fun aLiveCounterIsCountedFromReadingToReading() {
        val meter = TrafficMeter.forAndroid(34)
        assertNull(meter.rate(0, 1_000_000, 0))
        assertEquals(8_000 to 80, meter.rate(1_500, 2_500_000, 15_000))
        // A reading brought forward counts from the one a second before it.
        assertEquals(8_000 to 63, meter.rate(1_900, 2_900_000, 15_000))
        assertEquals(0 to 0, meter.rate(3_400, 2_900_000, 15_000))
        assertEquals(4_000 to 8, meter.rate(4_900, 3_650_000, 16_500))
    }

    @Test
    fun aPauseAResetAndNoCounters() {
        val meter = TrafficMeter.forAndroid(35)
        meter.rate(0, 0, 0)
        meter.rate(1_300, 1_300 * BYTES_PER_MS, 0)
        // Ten minutes without readings: that one covers them, the next ones don't.
        val after = 600_000L
        assertEquals(0, meter.rate(after, 1_300 * BYTES_PER_MS, 0)!!.first)
        assertEquals(130_000, meter.rate(after + 1_300, 2_600 * BYTES_PER_MS, 0)!!.first)
        // The counters began again (flight mode), then there are none.
        assertNull(meter.rate(after + 2_600, 10, 0))
        assertEquals(1_000, meter.rate(after + 4_600, 10 + 250_000, 0)!!.first)
        assertNull(meter.rate(after + 6_000, -1, -1))
        assertNull(meter.rate(after + 7_500, 10 + 500_000, 0))
        assertEquals(0 to 0, meter.rate(after + 9_000, 10 + 500_000, 0))
    }
}
