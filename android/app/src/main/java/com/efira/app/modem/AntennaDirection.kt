package com.efira.app.modem

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Where a cell's antenna looks, from where the phone was on it: the mean of the directions from the site to those spots.
 * A road by a site shows one edge of a sector as readily as its middle, so it takes spots seen over [LEAST_ARC] at least.
 *
 * Beside known azimuths the mean is typically 7° off over an arc of 60° and more, and up to 67° off over 30°; it is given
 * as an azimuth antennas are set to ([usual]).
 */
object AntennaDirection {
    /** Degrees the spots have to be spread over, seen from the site. */
    private const val LEAST_ARC = 60.0
    private const val LEAST_SPOTS = 5

    /** Of the spots, those that may lie outside the arc: a stray one does not make it wide. */
    private const val STRAY = 0.1

    /**
     * How much the directions have to agree: 1 all the same, 0 all around. A 120° sector evenly seen gives 0.83, half a
     * circle 0.64; less has no one direction (an indoor cell, one antenna all around).
     */
    private const val LEAST_AGREED = 0.6

    /** Under the antenna its direction says nothing, and far out the phone is on it by chance. */
    private const val NEAR_M = 100.0
    private const val FAR_M = 6_000.0

    /** A site that may be off by a metre turns the direction to a spot this many metres away by less than 20°. */
    private const val PER_ACCURACY = 3.0
    private const val METRES_PER_DEGREE = 111_195.0

    /** Degrees, 0–359, a [usual] azimuth; null if the [spots] do not tell. The site stands at [lat], [lon], or up to [accuracyM] away. */
    fun of(spots: List<LatLon>, lat: Double, lon: Double, accuracyM: Int): Int? {
        val least = maxOf(NEAR_M, accuracyM * PER_ACCURACY)
        val narrow = cos(Math.toRadians(lat))
        val directions = spots.mapNotNull { spot ->
            val east = (spot.lon - lon) * narrow
            val north = spot.lat - lat
            if (hypot(east, north) * METRES_PER_DEGREE in least..FAR_M) atan2(east, north) else null
        }
        if (directions.size < LEAST_SPOTS || arc(directions) < LEAST_ARC) return null
        val east = directions.sumOf { sin(it) }
        val north = directions.sumOf { cos(it) }
        if (hypot(east, north) < LEAST_AGREED * directions.size) return null
        return usual(Math.floorMod(Math.toDegrees(atan2(east, north)).roundToInt(), 360))
    }

    /**
     * The azimuth that [degrees] (0–359), an estimate, stands for. Of known sectors 90–97 % are set to a whole ten and nearly
     * all others to a five. An estimate is too coarse to tell a five from the tens beside it, so it is the nearest ten; a
     * five is left only where both are as near.
     */
    fun usual(degrees: Int): Int = if (degrees % 10 == 5) degrees else (degrees + 5) / 10 * 10 % 360

    /** The narrowest arc, degrees, that holds all [directions] (radians) but the [STRAY]. */
    internal fun arc(directions: List<Double>): Double {
        val sorted = directions.sorted()
        val held = ceil(sorted.size * (1 - STRAY)).toInt()
        if (held < 2) return 0.0
        return Math.toDegrees(sorted.indices.minOf { from ->
            val to = from + held - 1
            if (to < sorted.size) sorted[to] - sorted[from] else sorted[to - sorted.size] + 2 * PI - sorted[from]
        })
    }
}
