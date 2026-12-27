package com.efira.app.modem.shizuku

import com.efira.app.modem.Rat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A new network search by a second of other network types: they are always put back, by the app or by the guard. */
class SearchAnewTest {
    private val sim = Sim(0, 5)
    private val all = NetworkTypes.mask(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR))
    private val scripts = ArrayList<String>()
    private var free = true
    private val guard = RadioGuard("/data/local/tmp/mark", 4_711, 0)
    private val radio = FakeRadio().apply {
        reasons[NetworkTypes.USER] = all
        modems = mapOf(0 to all)
    }
    private val anew = SearchAnew(radio, { guard }, { script -> scripts += script; if (script == guard.busy() && free) "free\n" else "" }, pause = { radio.calls += "wait $it" })

    private fun types(mask: Long) = "types 0x%X".format(mask)

    @Test
    fun aSecondOfAnotherTechnologyAndBack() = runBlocking {
        assertTrue(anew.now(sim))
        assertEquals(listOf(types(NetworkTypes.mask(setOf(Rat.GSM))), "wait 1000", types(all)), radio.calls)
        assertEquals(listOf(guard.busy(), guard.arm(all), guard.disarm()), scripts)
    }

    @Test
    fun nothingIsTouchedWhileTheTypesAreBeingChanged() = runBlocking {
        free = false
        assertFalse(anew.now(sim))
        assertEquals(emptyList<String>(), radio.calls)
    }

    @Test
    fun aRefusedReturnIsTriedAgainAndThenLeftToTheGuard() = runBlocking {
        radio.onTypes = { mask -> if (mask == all) false else true.also { radio.reasons[NetworkTypes.USER] = mask } }
        anew.now(sim)
        assertEquals(3, radio.calls.count { it == types(all) })
        assertFalse(guard.disarm() in scripts)
    }

    @Test
    fun theTechnologyTheSimIsOnIsNoneToSendItTo() = runBlocking {
        // GSM as Android numbers it; and a modem without 3G.
        radio.networkType = 16
        radio.modems = mapOf(0 to NetworkTypes.mask(setOf(Rat.GSM, Rat.LTE, Rat.NR)))
        anew.now(sim)
        assertEquals(types(NetworkTypes.mask(setOf(Rat.NR))), radio.calls.first())
    }
}
