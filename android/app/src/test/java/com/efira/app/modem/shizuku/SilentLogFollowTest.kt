package com.efira.app.modem.shizuku

import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.HelperLink
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/** Samsung's logger is the system's: once Shizuku, the helper and its guard are gone together, only the app can stop it. */
class SilentLogFollowTest {
    private var now = 1_000L
    private var shizuku = true
    private var wanted = true
    private var broken = false
    private var starts = 0
    private var stops = 0
    private var reply = """{"ok":true,"log":"reading","joined":false}"""

    private val helper = object : HelperLink {
        override fun ensure() {
            if (!shizuku) throw IOException("Shizuku is not running")
            starts++
        }

        override fun request(body: JSONObject): JSONObject = if (broken) throw IOException("closed the connection") else JSONObject(reply)
        override fun requestBytes(body: JSONObject) = JSONObject() to ByteArray(0)
        override fun close() = Unit
        override fun stop() = Unit
    }

    private lateinit var follow: SilentLogFollow

    init {
        follow = SilentLogFollow(helper, fresh = {}, stopLogger = { stops++ }, clock = { now }) {
            follow.follows(helper.request(JSONObject().put("cmd", "stats")))
            null
        }
    }

    private fun round(after: Long = 0) {
        now += after
        follow.next(null, { shizuku }, { wanted })
    }

    @Test
    fun aLoggerLeftWithoutShizukuIsStoppedOnce() {
        round()
        shizuku = false
        round()
        assertEquals(SamsungSilentLog.State.NoShizuku, follow.state.value)
        // The guard, if it is there, goes first.
        round(SilentLogFollow.GUARD_MS - 1)
        assertEquals(0, stops)
        round(1)
        assertEquals(1, stops)
        round(60_000)
        assertEquals(1, stops)
    }

    @Test
    fun aHelperThatBreaksBeforeShizukuIsMissedIsNoOther() {
        round()
        broken = true
        round()
        shizuku = false
        round()
        round(SilentLogFollow.GUARD_MS)
        assertEquals(1, stops)
    }

    @Test
    fun someoneElsesRecordingIsLeftAlone() {
        reply = """{"ok":true,"log":"reading","joined":true}"""
        round()
        shizuku = false
        round()
        round(60_000)
        assertEquals(0, stops)
    }

    @Test
    fun aLoggerThatDoesNotRecordIsNotStopped() {
        for (word in listOf("otp", "stopped", "failed")) {
            shizuku = true
            reply = """{"ok":true,"log":"$word","joined":false}"""
            round()
            shizuku = false
            round()
            round(60_000)
        }
        assertEquals(0, stops)
    }

    @Test
    fun theNextHelperEndsWhatTheLastOneLeft() {
        round()
        shizuku = false
        round()
        shizuku = true
        round(1_000)
        assertEquals(2, starts)
        round(60_000)
        assertEquals(0, stops)
    }

    @Test
    fun switchedOffMeanwhileItIsStoppedAllTheSame() {
        round()
        shizuku = false
        round()
        wanted = false
        shizuku = true
        round(SilentLogFollow.GUARD_MS)
        assertEquals(1, stops)
    }

    @Test
    fun withShizukuTheGuardStopsIt() {
        round()
        wanted = false
        round()
        shizuku = false
        round(60_000)
        assertEquals(0, stops)
    }

    @Test
    fun theEndOfTheReadingsDoesNotWait() = runBlocking {
        val base = flow<Reading> {
            repeat(3) {
                emit(Reading.Cells(RadioSnapshot(SourceKind.ANDROID, it.toLong(), emptyList())))
                kotlinx.coroutines.delay(150)
                shizuku = it < 1
            }
        }
        follow.over(base, { shizuku }, { wanted }).take(3).toList()
        assertEquals(1, stops)
        assertEquals(SamsungSilentLog.State.Off, follow.state.value)
    }

    @Test
    fun theEndOfTheReadingsWithShizukuIsTheGuards() = runBlocking {
        val base = flow<Reading> { emit(Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 0, emptyList()))) }
        follow.over(base, { shizuku }, { wanted }).toList()
        assertEquals(0, stops)
    }
}
