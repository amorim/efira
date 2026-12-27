package com.efira.app.modem

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * [accuracyM]: the radius the phone gives for its own place (68 %); null where that is not known, as in a log. The
 * overload is for the viewers' Java readers.
 */
class LatLon @JvmOverloads constructor(val lat: Double, val lon: Double, val accuracyM: Float? = null)

object Geo {
    /** B8 is heard from 15 km and more, nothing from beyond this: a cell is not named by a site further away. */
    const val MAX_DISTANCE_M = 60_000.0

    fun distance(from: LatLon, to: LatLon): Double = distance(from.lat, from.lon, to.lat, to.lon)

    /** Metres along the great circle. */
    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * EARTH_M * asin(sqrt(a))
    }

    /** Which way [to] is from [from], degrees from the north, 0 to 360. */
    fun bearing(from: LatLon, to: LatLon): Double {
        val lat = Math.toRadians(from.lat)
        val there = Math.toRadians(to.lat)
        val dLon = Math.toRadians(to.lon - from.lon)
        return (Math.toDegrees(atan2(sin(dLon) * cos(there), cos(lat) * sin(there) - sin(lat) * cos(there) * cos(dLon))) + 360) % 360
    }

    /** The place [metres] from [lat], [lon] towards [bearing], for some kilometres at most. */
    fun towards(lat: Double, lon: Double, bearing: Double, metres: Double): LatLon {
        val angle = Math.toRadians(bearing)
        val north = Math.toDegrees(metres * cos(angle) / EARTH_M)
        return LatLon(lat + north, lon + Math.toDegrees(metres * sin(angle) / EARTH_M) / cos(Math.toRadians(lat)))
    }

    private const val EARTH_M = 6_371_008.8
}
