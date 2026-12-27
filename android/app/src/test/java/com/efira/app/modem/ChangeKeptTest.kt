package com.efira.app.modem

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A change without root runs in the radio's own scope while the page that asked for it may be left. */
class ChangeKeptTest {
    private class Radio {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val begun = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<String>()

        suspend fun lock(): String = scope.async {
            begun.complete(Unit)
            answer.await()
        }.await()
    }

    @Test
    fun theAnswerIsKeptThoughTheCallerIsGone() = runBlocking {
        val radio = Radio()
        val notes = ArrayList<String>()
        var shown = false
        val page = CoroutineScope(Dispatchers.Default + Job()).launch {
            withContext(Dispatchers.IO) { changeKept({ radio.lock() }) { notes += it } }
            shown = true
        }
        withTimeout(WAIT_MS) { radio.begun.await() }
        page.cancel()
        radio.answer.complete("LTE bands 8")
        withTimeout(WAIT_MS) { page.join() }
        assertEquals(listOf("LTE bands 8"), notes)
        assertTrue(page.isCancelled)
        assertFalse(shown)
    }

    @Test
    fun theCallerThatStaysGetsTheAnswer() = runBlocking {
        val radio = Radio()
        val notes = ArrayList<String>()
        radio.answer.complete("LTE bands 3")
        assertEquals("LTE bands 3", changeKept({ radio.lock() }) { notes += it })
        assertEquals(listOf("LTE bands 3"), notes)
    }

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
