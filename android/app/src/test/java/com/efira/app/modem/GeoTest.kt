package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Test

class GeoTest {
    @Test
    fun aPlaceTowardsABearingIsThatWayAndThatFar() {
        val from = LatLon(51.27, 6.52)
        for (bearing in 0 until 360 step 15) {
            val there = Geo.towards(from.lat, from.lon, bearing.toDouble(), 500.0)
            assertEquals(500.0, Geo.distance(from, there), 0.5)
            val back = Geo.bearing(from, there)
            assertEquals(0.0, (back - bearing + 540) % 360 - 180, 0.05)
        }
    }
}
