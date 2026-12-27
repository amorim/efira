package com.efira.app.modem

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where a satellite is and how it moves, as its cell broadcasts it: Earth-fixed coordinates (WGS 84; X through the
 * Greenwich meridian, Z through the north pole) in metres and metres a second.
 */
data class SatelliteOrbit(val x: Double, val y: Double, val z: Double, val vx: Double, val vy: Double, val vz: Double) {
    private val radius: Double get() = sqrt(x * x + y * y + z * z)

    /** The point below it, degrees, seen from the Earth's centre. */
    val latitude: Double get() = Math.toDegrees(asin(z / radius))
    val longitude: Double get() = Math.toDegrees(atan2(y, x))

    /** Metres above the equator's radius. */
    val altitude: Double get() = radius - EQUATOR_M

    /**
     * "GEO" for one that turns with the Earth (at its height and all but still over the ground; an inclined one sways a
     * few degrees a day), else by height "LEO" or "MEO"; null above that.
     */
    val kind: String?
        get() = when {
            abs(radius - GEOSTATIONARY_M) < GEOSTATIONARY_SPREAD_M && speed < STILL_M_S -> "GEO"
            altitude < LEO_MOST_M -> "LEO"
            radius < GEOSTATIONARY_M -> "MEO"
            else -> null
        }

    /** How far its orbit is tilted against the equator, degrees: a geostationary one sways that far north and south each day. */
    val inclination: Double
        get() {
            // As seen from the stars, the Earth's turning is part of its speed.
            val sx = vx - TURNING * y
            val sy = vy + TURNING * x
            val hx = y * vz - z * sy
            val hy = z * sx - x * vz
            val hz = x * sy - y * sx
            return Math.toDegrees(atan2(sqrt(hx * hx + hy * hy), hz))
        }

    /** Where it is [seconds] later, drawn by the Earth's gravity alone. */
    fun after(seconds: Double): SatelliteOrbit {
        if (seconds <= 0) return this
        // Among the stars, where nothing but gravity bends its way; then back onto the Earth, turned meanwhile.
        var px = x
        var py = y
        var pz = z
        var sx = vx - TURNING * y
        var sy = vy + TURNING * x
        var sz = vz
        val steps = ceil(seconds / STEP_S).toInt()
        val step = seconds / steps
        repeat(steps) {
            px += sx * step / 2
            py += sy * step / 2
            pz += sz * step / 2
            val far = sqrt(px * px + py * py + pz * pz)
            val pull = -GRAVITY / (far * far * far) * step
            sx += px * pull
            sy += py * pull
            sz += pz * pull
            px += sx * step / 2
            py += sy * step / 2
            pz += sz * step / 2
        }
        val turned = TURNING * seconds
        val ex = cos(turned) * px + sin(turned) * py
        val ey = -sin(turned) * px + cos(turned) * py
        return SatelliteOrbit(
            ex, ey, pz,
            cos(turned) * sx + sin(turned) * sy + TURNING * ey, -sin(turned) * sx + cos(turned) * sy - TURNING * ex, sz,
        )
    }

    /** Over the turning Earth, m/s. */
    val speed: Double get() = sqrt(vx * vx + vy * vy + vz * vz)

    /** Where the point below it moves, as a compass bearing in degrees. */
    val course: Double
        get() {
            val lat = Math.toRadians(latitude)
            val lon = Math.toRadians(longitude)
            val east = -sin(lon) * vx + cos(lon) * vy
            val north = -sin(lat) * cos(lon) * vx - sin(lat) * sin(lon) * vy + cos(lat) * vz
            return (Math.toDegrees(atan2(east, north)) + 360) % 360
        }

    /**
     * How the satellite stands in the sky of a place: the way there in metres, height above the horizon and compass bearing
     * in degrees, and how fast the way grows, m/s.
     */
    data class Look(val distance: Double, val elevation: Double, val azimuth: Double, val receding: Double) {
        /** How much higher a carrier of [mhz] arrives for the satellite's motion alone, Hz. */
        fun dopplerHz(mhz: Double): Double = -receding / LIGHT_M_S * mhz * 1e6
    }

    /** From [place], on the ellipsoid: a phone's own height changes nothing here. */
    fun from(place: LatLon): Look {
        val lat = Math.toRadians(place.lat)
        val lon = Math.toRadians(place.lon)
        val normal = EQUATOR_M / sqrt(1 - ECCENTRICITY_2 * sin(lat) * sin(lat))
        val dx = x - normal * cos(lat) * cos(lon)
        val dy = y - normal * cos(lat) * sin(lon)
        val dz = z - normal * (1 - ECCENTRICITY_2) * sin(lat)
        val east = -sin(lon) * dx + cos(lon) * dy
        val north = -sin(lat) * cos(lon) * dx - sin(lat) * sin(lon) * dy + cos(lat) * dz
        val up = cos(lat) * cos(lon) * dx + cos(lat) * sin(lon) * dy + sin(lat) * dz
        val distance = sqrt(dx * dx + dy * dy + dz * dz)
        return Look(distance, Math.toDegrees(asin(up / distance)), (Math.toDegrees(atan2(east, north)) + 360) % 360, (dx * vx + dy * vy + dz * vz) / distance)
    }

    companion object {
        const val LIGHT_M_S = 299_792_458.0

        /** The Earth's, radians a second. */
        private const val TURNING = 7.2921159e-5

        /** Its pull: the gravitational constant times its mass, m³/s². */
        private const val GRAVITY = 3.986004418e14
        private const val STEP_S = 10.0
        private const val EQUATOR_M = 6_378_137.0
        private const val ECCENTRICITY_2 = 0.00669437999014
        private const val GEOSTATIONARY_M = 42_164_000.0
        private const val GEOSTATIONARY_SPREAD_M = 200_000.0
        private const val STILL_M_S = 1_000.0
        private const val LEO_MOST_M = 2_000_000.0

        /** Above the highest elliptical orbits in use. */
        private const val HIGHEST_M = 50_000_000.0

        /**
         * From PositionStateVector and VelocityStateVector (TS 36.331): steps of 1.3 m and 0.06 m/s. Null for a place no
         * satellite with cells has: an anonymous copy of a log clears the fields' bits, which puts each at its least.
         */
        fun ofStateVectors(position: List<Long>, velocity: List<Long>): SatelliteOrbit? {
            if (position.size != 3 || velocity.size != 3) return null
            val (x, y, z) = position.map { it * 1.3 }
            val (vx, vy, vz) = velocity.map { it * 0.06 }
            return SatelliteOrbit(x, y, z, vx, vy, vz).takeIf { it.altitude in 100_000.0..HIGHEST_M }
        }
    }
}
