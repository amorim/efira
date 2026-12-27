package com.efira.app.modem.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The way to the modem without root that a phone is offered. */
class NoRootWayTest {
    private fun way(unisoc: Boolean = false, mediatek: Boolean = false, app: Boolean = false, samsung: Boolean = false, service: Boolean = false) =
        NoRootWay.of(unisoc, mediatek, { app }, samsung, { service })

    @Test
    fun aLoggerGoesBeforeTheServiceMode() {
        assertEquals(NoRootWay.MEDIATEK_LOG, way(mediatek = true, app = true))
        assertEquals(NoRootWay.MEDIATEK_LOG, way(mediatek = true, app = true, service = true))
        assertEquals(NoRootWay.SAMSUNG_LOG, way(samsung = true, service = true))
        // A Galaxy with a UNISOC modem.
        assertEquals(NoRootWay.UNISOC_LOG, way(unisoc = true, service = true))
    }

    @Test
    fun aMediatekGalaxyWithoutTheLoggersApp() {
        assertEquals(NoRootWay.SERVICE_MODE, way(mediatek = true, service = true))
        // Before Android 10 the service mode has no window: the log begun by hand is all there is.
        assertEquals(NoRootWay.MEDIATEK_LOG, way(mediatek = true))
    }

    @Test
    fun aSamsungWithOnlyTheServiceMode() = assertEquals(NoRootWay.SERVICE_MODE, way(service = true))

    @Test
    fun otherPhonesHaveNone() = assertNull(way())
}
