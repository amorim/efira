package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Test

/** EVS named with the bandwidth a Pixel's IMS service gives. */
class EvsBandTest {
    @Test
    fun evsNames() {
        assertEquals("EVS-SWB 24.4", withEvsBand("EVS 24.4", 32_000))
        assertEquals("EVS-FB", withEvsBand("EVS", 48_000))
        assertEquals("EVS-NB 7.2", withEvsBand("EVS 7.2", 8_000))
        assertEquals("EVS IO 12.65", withEvsBand("EVS IO 12.65", 16_000))
        assertEquals("AMR-WB 12.65", withEvsBand("AMR-WB 12.65", 16_000))
        assertEquals("EVS 24.4", withEvsBand("EVS 24.4", null))
    }
}
