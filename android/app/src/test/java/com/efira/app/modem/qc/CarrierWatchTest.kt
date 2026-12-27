package com.efira.app.modem.qc

import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Test

/** When missing carriers are reported, and when memory-device mode is worth trying. */
class CarrierWatchTest {
    private val watch = CarrierWatch()
    private var now = 1_000_000L

    /** One round a second for [seconds]; the last one's answer. */
    private fun run(
        seconds: Int, vararg sims: CarrierWatch.Sim, memoryDevice: Boolean = false, session: String = "off", dci: Boolean = true,
    ): Map<Int, CarrierGap> {
        var found = emptyMap<Int, CarrierGap>()
        repeat(seconds) {
            now += 1_000
            found = watch.round(now, sims.toList(), memoryDevice, session, dci)
        }
        return found
    }

    private fun sim(carriers: Boolean?, rat: Rat? = Rat.LTE, slot: Int = 0) = CarrierWatch.Sim(slot, rat, carriers)

    @Test
    fun aFirstLogHasFifteenSeconds() {
        assertEquals(emptyMap<Int, CarrierGap>(), run(15, sim(false)))
        assertEquals(mapOf(0 to CarrierGap.DCI), run(1, sim(false)))
        assertEquals(emptyMap<Int, CarrierGap>(), run(1, sim(true)))
    }

    @Test
    fun aHelperThatHasNotAnsweredIsStillAwaited() {
        assertEquals(emptyMap<Int, CarrierGap>(), run(60, sim(null)))
        assertEquals(emptyMap<Int, CarrierGap>(), run(15, sim(false)))
        // The helper starting again in between does not begin the count anew.
        run(3, sim(null))
        assertEquals(mapOf(0 to CarrierGap.DCI), run(1, sim(false)))
    }

    @Test
    fun dciThatWorkedIsNotBlamed() {
        run(5, sim(true))
        assertEquals(mapOf(0 to CarrierGap.MODEM), run(20, sim(false)))
        // The other SIM's carriers count too: idle on the same cell, the modem logs under one SIM only.
        assertEquals(mapOf(1 to CarrierGap.MODEM), run(20, sim(true), sim(false, slot = 1)))
    }

    @Test
    fun eachTechnologyIsJudgedByItself() {
        run(30, sim(true))
        assertEquals(emptyMap<Int, CarrierGap>(), run(15, sim(false, Rat.NR)))
        assertEquals(mapOf(0 to CarrierGap.DCI), run(1, sim(false, Rat.NR)))
    }

    @Test
    fun memoryDeviceIsNotOfferedTwice() {
        run(20, sim(false))
        // The other mode gets its own fifteen seconds.
        assertEquals(emptyMap<Int, CarrierGap>(), run(15, sim(false), memoryDevice = true, session = "on: processor 0 over the router"))
        assertEquals(mapOf(0 to CarrierGap.MODEM), run(1, sim(false), memoryDevice = true, session = "on: processor 0 over the router"))
        assertEquals(mapOf(0 to CarrierGap.BUSY), run(1, sim(false), memoryDevice = true, session = "busy: pid 1 x holds processor 0"))
    }

    @Test
    fun aSessionAlreadyInUseIsNotOffered() {
        // No DCI client: the helper reads through its own session as it is.
        assertEquals(mapOf(0 to CarrierGap.MODEM), run(20, sim(false), session = "on: processor 0 over the router", dci = false))
        // An external modem is read as a memory device under either setting.
        assertEquals(mapOf(0 to CarrierGap.MODEM), run(20, sim(false), session = "on: processor 1 over /dev/diag"))
    }

    @Test
    fun otherNetworksHaveNoCarriers() {
        assertEquals(emptyMap<Int, CarrierGap>(), run(60, sim(false, Rat.GSM)))
        assertEquals(emptyMap<Int, CarrierGap>(), run(60, sim(false, rat = null)))
        run(20, sim(false))
        assertEquals(emptyMap<Int, CarrierGap>(), run(1, sim(false, Rat.WCDMA)))
    }

    @Test
    fun aPauseInReadingIsNotSilence() {
        run(5, sim(false))
        now += 3_600_000
        assertEquals(emptyMap<Int, CarrierGap>(), run(15, sim(false)))
        assertEquals(mapOf(0 to CarrierGap.DCI), run(1, sim(false)))
    }
}
