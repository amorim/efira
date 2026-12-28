package com.efira.app.modem.shizuku

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ShizukuAwayTest {
    private fun following(comesMs: Long, body: suspend (ShizukuAway, MutableStateFlow<Boolean?>, () -> Int) -> Unit) = runBlocking {
        var found = 0
        val away = ShizukuAway(comesMs) { found++ }
        val waits = MutableStateFlow<Boolean?>(null)
        val job = launch { away.follow(waits) }
        withTimeout(10_000) { body(away, waits) { found } }
        job.cancel()
    }

    @Test fun toldOnceItStaysAwayAndGoneWhenItComes() = following(50) { away, waits, found ->
        waits.value = true
        away.shown.first { it }
        assertEquals(1, found())
        waits.value = false
        away.shown.first { !it }
        waits.value = true
        away.shown.first { it }
        assertEquals(2, found())
    }

    /** At the app's start Shizuku's service comes a moment later. */
    @Test fun notToldWhileItMayStillCome() = following(400) { away, waits, found ->
        waits.value = true
        delay(100)
        assertFalse(away.shown.value)
        waits.value = false
        delay(600)
        assertFalse(away.shown.value)
        assertEquals(0, found())
    }

    /** The readings end with the app in the background and begin again: neither tells it anew. */
    @Test fun putOffUntilItHasBeenThere() = following(50) { away, waits, found ->
        waits.value = true
        away.shown.first { it }
        away.putOff()
        waits.value = null
        delay(50)
        waits.value = true
        delay(200)
        assertFalse(away.shown.value)
        assertEquals(1, found())
        waits.value = false
        delay(50)
        waits.value = true
        away.shown.first { it }
    }

    @Test fun onlyAWantedLogWaits() {
        assertEquals(false, ShizukuAway.waits(wanted = false, off = false, without = true))
        assertNull(ShizukuAway.waits(wanted = true, off = true, without = false))
        assertEquals(true, ShizukuAway.waits(wanted = true, off = false, without = true))
        assertEquals(false, ShizukuAway.waits(wanted = true, off = false, without = false))
    }
}
