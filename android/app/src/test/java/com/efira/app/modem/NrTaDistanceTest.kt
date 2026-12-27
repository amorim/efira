package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The distance of an NR timing advance depends on the subcarrier spacing its steps are counted in. */
class NrTaDistanceTest {
    private fun metres(ta: Int, scsKhz: Int?): Double = nrTaMetres(ta, scsKhz)!!

    /** 16·64·Tc / 2^µ at the speed of light, there and back (TS 38.211 4.1: Tc = 1 / (480 kHz · 4096)). */
    @Test
    fun aStepIsWhatTheSpecificationSays() {
        for ((mu, scs) in listOf(15, 30, 60, 120).withIndex()) {
            val tc = 1.0 / (480_000.0 * 4096)
            assertEquals("$scs kHz", 299_792_458.0 * 16 * 64 * tc / (1 shl mu) / 2, metres(1, scs), 0.1)
        }
    }

    /** One place, heard on n3 at 15 kHz and on n78 at 30 kHz: twice the steps, the same way. */
    @Test
    fun theSameWayAtTwoSpacings() {
        assertEquals(3_672.0, metres(47, 15), 1.0)
        assertEquals(metres(47, 15), metres(94, 30), 0.01)
    }

    @Test
    fun noDistanceWithoutASpacing() {
        assertNull(nrTaMetres(8, null))
        // An SSB's spacing only, never a data channel's.
        assertNull(nrTaMetres(8, 240))
        assertEquals(0.0, metres(0, 30), 0.0)
    }
}
