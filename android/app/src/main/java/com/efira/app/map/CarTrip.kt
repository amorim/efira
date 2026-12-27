package com.efira.app.map

import com.efira.app.core.TrackMetric
import com.efira.app.modem.LatLon
import com.efira.app.modem.Rat
import com.efira.app.modem.Sample
import com.efira.app.modem.log.Timed

/**
 * Summary of a Car mode drive, built when it ends: duration, distance, and per SIM how the level went. Computed from
 * the session's readings and fixes between the drive's ends (ModemSession.samplesUpTo and placesUpTo), so nothing is
 * counted while driving and a drive is whatever the log holds.
 */
class CarTrip(val fromAt: Long, val toAt: Long, val metres: Double, val sims: Map<Int, Sim>) {
    /**
     * One SIM's part of the drive. A reading stands until the next one, at most [ModemTrack.SERVE_REACH_MS] (the one
     * standing when the drive began counts from its start); time not covered is [lostMs], without a serving cell. Level
     * and quality are those the map's track is coloured by (RSRP and SINR; with an LTE anchor, the NR leg's SS-RSRP).
     * [levelMs]: time at each level, by technology ([Rat.ordinal]) and whole dBm from [LEVEL_LOW] up, so the summary
     * can colour it by that technology's legend. [nrMs]: time on NR, standalone or as a leg.
     */
    class Sim(
        val servedMs: Long,
        val lostMs: Long,
        val levelMs: Array<LongArray>,
        val level: Double?,
        val quality: Double?,
        val worst: Double?,
        val handovers: Int,
        val nrMs: Long,
    )

    companion object {
        const val LEVEL_LOW = -150
        const val LEVEL_HIGH = -30

        /** The drive from [fromAt] to [toAt]; [samples]: each SIM's readings by slot, in time order. */
        fun of(places: List<Timed<LatLon>>, samples: Map<Int, List<Sample>>, fromAt: Long, toAt: Long): CarTrip = CarTrip(
            fromAt, toAt,
            ModemTrack.length(places.filter { it.at in fromAt..toAt }),
            samples.mapValues { (_, all) -> sim(all, fromAt, toAt) },
        )

        private fun sim(all: List<Sample>, fromAt: Long, toAt: Long): Sim {
            val levelMs = Array(Rat.entries.size) { LongArray(LEVEL_HIGH - LEVEL_LOW + 1) }
            var served = 0L
            var nr = 0L
            var handovers = 0
            var last: Long? = null
            val level = Mean()
            val quality = Mean()
            var worst: Double? = null
            for ((index, sample) in all.withIndex()) {
                if (sample.at > toAt) break
                val until = minOf(all.getOrNull(index + 1)?.at ?: toAt, toAt, sample.at + ModemTrack.SERVE_REACH_MS)
                val span = (until - maxOf(sample.at, fromAt)).coerceAtLeast(0L)
                // The reading standing at the start counts from the first moment, as far as it reaches; without one,
                // the time before the first reading counts as without service (and not on NR).
                if (sample.at < fromAt && span == 0L) continue
                served += span
                sample.cellId?.let { cell ->
                    if (last != null && cell != last) handovers++
                    last = cell
                }
                if (sample.rat == Rat.NR || sample.nrRsrp != null) nr += span
                ModemTrack.valueOf(sample, TrackMetric.RSRP)?.let { (value, rat) ->
                    levelMs[rat.ordinal][value.toInt().coerceIn(LEVEL_LOW, LEVEL_HIGH) - LEVEL_LOW] += span
                    // RxLev is a whole carrier's power, no part of a mean of reference signals.
                    if (rat != Rat.GSM) {
                        level.add(value, span)
                        worst = minOf(worst ?: value, value)
                    }
                }
                ModemTrack.valueOf(sample, TrackMetric.SINR)?.let { (value, _) -> quality.add(value, span) }
            }
            return Sim(served, (toAt - fromAt - served).coerceAtLeast(0L), levelMs, level.value, quality.value, worst, handovers, nr)
        }
    }

    /** Time-weighted mean; readings with no time between them (a single one) get a plain mean. */
    private class Mean {
        private var timed = 0.0
        private var time = 0L
        private var sum = 0.0
        private var count = 0

        fun add(value: Double, span: Long) {
            timed += value * span
            time += span
            sum += value
            count++
        }

        val value: Double? get() = if (time > 0) timed / time else if (count > 0) sum / count else null
    }
}
