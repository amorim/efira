package com.efira.app.modem.mtk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoggerLeftTest {
    private enum class Whose { OURS, THEIRS }

    /** The phone, with one logger: whose recording goes on in it, and which was stopped by this app. */
    private class Rig : LoggerLeft.Phone {
        override var kept: LoggerLeft.Run? = null
        var starts = 7
        var clock = 1_000_000L
        val notes = HashSet<String>()

        /** This app may not look for the notes. */
        var blind = false
        var obeyed = true
        var expected = false
        var allowed = 0
        var recording: Whose? = null
        val stopped = ArrayList<Whose?>()
        var told = emptyList<String>()

        override fun there(note: String): Boolean? = if (blind) null else note in notes
        override fun boot(): Int = starts
        override fun now(): Long = clock
        override fun allow() { allowed++ }
        override fun obeys(): Boolean = obeyed
        override fun due(): Boolean = expected
        override fun tell(commands: List<String>, leaving: Boolean): Boolean {
            if (!obeyed) return false
            told = commands
            stopped += recording
            recording = null
            return true
        }

        /** The logger goes on with whatever it was at. */
        fun restart(up: Long = 60_000) { starts++; clock = up }
    }

    private val rig = Rig()
    private var ended = 0
    private val left = LoggerLeft(rig) { ended++ }

    /** [seconds] of readings by the helper. */
    private fun read(seconds: Int, by: LoggerLeft = left, note: String = NOTE) {
        rig.notes += note
        rig.recording = Whose.OURS
        repeat(seconds) {
            by.round(wanted = true, shell = true)
            by.reads(note, STOPS)
            rig.clock += 1_000
        }
    }

    /** [seconds] of readings without it. */
    private fun wait(seconds: Int, by: LoggerLeft = left, shell: Boolean = false, wanted: Boolean = true) = repeat(seconds) {
        by.round(wanted, shell)
        rig.clock += 1_000
    }

    /** The helper's guard, or the next helper, is through with the run. */
    private fun closed(note: String = NOTE) {
        rig.notes -= note
        rig.recording = null
    }

    private fun stopped(vararg whose: Whose?) = assertEquals(whose.toList(), rig.stopped)

    // ── With the shell user there ──

    @Test
    fun lookedForOnceWhereTheLogIsNotRead() {
        wait(3, shell = true, wanted = false)
        assertEquals(1, ended)
    }

    @Test
    fun aReadingEndsItByItself() {
        read(3)
        // Turned off: the helper's guard stops the logger.
        wait(3, shell = true, wanted = false)
        assertEquals(0, ended)
        closed()
        wait(1, shell = true, wanted = false)
        assertNull(rig.kept)
        stopped()
    }

    @Test
    fun turnedOffWhileTheShellUserWasAway() {
        read(1)
        wait(1)
        wait(1, wanted = false)
        assertEquals(0, ended)
        wait(3, shell = true, wanted = false)
        assertEquals(1, ended)
    }

    @Test
    fun eachTimeThatUserComesBack() {
        repeat(2) {
            wait(1, shell = true, wanted = false)
            wait(1, wanted = false)
        }
        assertEquals(2, ended)
    }

    // ── Without ──

    @Test
    fun leftAloneTheAppStopsItOnceTheGuardHadItsTime() {
        read(5)
        wait(30)
        stopped()
        assertFalse(left.asks.value)
        wait(60)
        stopped(Whose.OURS)
        assertEquals(STOPS, rig.told)
        assertNull(rig.kept)
        assertFalse(left.asks.value)
    }

    @Test
    fun soItDoesWithTheLogTurnedOffMeanwhile() {
        read(5)
        wait(60, wanted = false)
        stopped(Whose.OURS)
    }

    @Test
    fun aGuardThatWasStillThereDidIt() {
        read(5)
        wait(8)
        closed()
        rig.recording = Whose.THEIRS
        wait(60)
        stopped()
        assertNull(rig.kept)
    }

    @Test
    fun thatUserBackInTimeTheNextHelperDoesIt() {
        read(5)
        wait(20)
        wait(3, shell = true)
        wait(20)
        stopped()
    }

    @Test
    fun closedInTheMeantimeItIsStoppedAtOnce() {
        read(5)
        left.leave()
        stopped()
        wait(5)
        left.leave()
        stopped(Whose.OURS)
        assertNull(rig.kept)
    }

    @Test
    fun closedAfterItWasPutAwayItIsNot() {
        read(5)
        wait(5)
        rig.clock += LoggerLeft.PAUSE_MS
        wait(5)
        left.leave()
        stopped()
        assertEquals(NOTE, rig.kept?.note)
    }

    @Test
    fun putAwayMeanwhileThePersonIsAsked() {
        read(5)
        wait(10)
        // Long enough to begin a recording by hand.
        rig.clock += LoggerLeft.PAUSE_MS
        rig.recording = Whose.THEIRS
        wait(60)
        stopped()
        assertTrue(left.asks.value)
        left.stopNow()
        stopped(Whose.THEIRS)
        assertFalse(left.asks.value)
        rig.recording = Whose.THEIRS
        wait(200)
        stopped(Whose.THEIRS)
        assertFalse(left.asks.value)
    }

    @Test
    fun aRunOfAnotherProcessOfTheApp() {
        read(5)
        val next = LoggerLeft(rig)
        wait(60, by = next)
        stopped()
        assertTrue(next.asks.value)
        // Also with the log turned off since.
        wait(5, by = next, wanted = false)
        assertTrue(next.asks.value)
        // The shell user is there again: the helper sees to it.
        wait(1, by = next, shell = true)
        assertFalse(next.asks.value)
        stopped()
    }

    @Test
    fun nobodyIsAskedAboutARunThatWasEnded() {
        read(5)
        closed()
        val next = LoggerLeft(rig)
        wait(60, by = next)
        assertFalse(next.asks.value)
        assertNull(rig.kept)
    }

    @Test
    fun anAppThatCannotLookForTheNoteDoesNothing() {
        rig.blind = true
        read(5)
        // Turned off in the usual way, and a recording begun by hand long after.
        closed()
        wait(3_600, shell = true, wanted = false)
        rig.recording = Whose.THEIRS
        wait(60, wanted = false)
        stopped()
        read(5)
        wait(60)
        stopped()
        assertFalse(left.asks.value)
    }

    @Test
    fun aHelperThatWasGoneLongBeforeTheShellUser() {
        read(5)
        // Its stop did not get through, so the note stays; the log is not wanted any more.
        wait(600, shell = true, wanted = false)
        rig.recording = Whose.THEIRS
        wait(60, wanted = false)
        stopped()
        assertTrue(left.asks.value)
    }

    // ── After a restart of the phone ──

    @Test
    fun afterTheRestartOfThePhone() {
        read(5)
        // Unlocked hours later: only then does the logger go on.
        rig.restart(up = 9_000_000)
        val over = rig.now()
        rig.expected = true
        val next = LoggerLeft(rig)
        wait(120, by = next)
        assertFalse(next.asks.value)
        stopped()
        LoggerLeft(rig).restarted(over)
        stopped(Whose.OURS)
        rig.recording = Whose.THEIRS
        LoggerLeft(rig).restarted(over)
        wait(200, by = next)
        stopped(Whose.OURS)
        assertFalse(next.asks.value)
    }

    @Test
    fun calledFarTooLateAfterIt() {
        read(5)
        rig.restart()
        val over = rig.now()
        rig.clock += LoggerLeft.LATE_MS + 1
        LoggerLeft(rig).restarted(over)
        stopped()
        assertEquals(NOTE, rig.kept?.note)
    }

    @Test
    fun aRestartAfterARunThatWasEnded() {
        read(5)
        closed()
        rig.recording = Whose.THEIRS
        rig.restart()
        LoggerLeft(rig).restarted(rig.now())
        stopped()
    }

    @Test
    fun aQuestionLeftOpenOutlivesTheRestart() {
        read(5)
        val next = LoggerLeft(rig)
        wait(5, by = next)
        assertTrue(next.asks.value)
        // Not answered: they record by hand.
        rig.recording = Whose.THEIRS
        rig.restart()
        val over = rig.now()
        rig.clock += LoggerLeft.RESUMES_MS
        LoggerLeft(rig).restarted(over)
        stopped()
        val last = LoggerLeft(rig)
        wait(5, by = last)
        assertTrue(last.asks.value)
    }

    @Test
    fun aPhoneThatDoesNotTellOfItsStart() {
        read(5)
        rig.restart()
        // Not on again yet: a stop is lost.
        rig.recording = null
        val next = LoggerLeft(rig)
        wait(5, by = next)
        assertTrue(next.asks.value)
        next.stopNow()
        assertFalse(next.asks.value)
        wait(20, by = next)
        rig.recording = Whose.OURS
        wait(60, by = next)
        stopped(null)
        assertFalse(next.asks.value)
        wait(60, by = next)
        stopped(null, Whose.OURS)
        assertNull(rig.kept)
    }

    @Test
    fun stoppedSoSoonAndThenOneBegunByHand() {
        read(5)
        rig.restart()
        val next = LoggerLeft(rig)
        wait(5, by = next)
        next.stopNow()
        // Off to the logger.
        rig.clock += LoggerLeft.PAUSE_MS + 1_000
        rig.recording = Whose.THEIRS
        wait(200, by = next)
        stopped(Whose.OURS)
        assertNull(rig.kept)
    }

    @Test
    fun askedLongAfterItsStart() {
        read(5)
        rig.restart(up = 9_000_000)
        val next = LoggerLeft(rig)
        wait(5, by = next)
        next.stopNow()
        stopped(Whose.OURS)
        assertNull(rig.kept)
        rig.recording = Whose.THEIRS
        wait(200, by = next)
        stopped(Whose.OURS)
    }

    @Test
    fun withTheShellUserThereAfterARestartTheHelperDoesIt() {
        read(5)
        rig.restart()
        val next = LoggerLeft(rig)
        next.round(wanted = true, shell = true)
        read(1, by = next, note = "another")
        next.restarted(rig.now())
        stopped()
    }

    // ── The logger ──

    @Test
    fun aLoggerThatDoesNotObey() {
        rig.obeyed = false
        read(5)
        wait(90)
        left.leave()
        assertEquals(NOTE, rig.kept?.note)
        assertFalse(left.asks.value)
        val next = LoggerLeft(rig)
        wait(60, by = next)
        assertFalse(next.asks.value)
        // Allowed by then.
        rig.obeyed = true
        read(5, by = next, note = "another")
        wait(40, by = next)
        stopped(Whose.OURS)
    }

    @Test
    fun itsModeMayChangeInTheMidstOfARun() {
        read(5)
        left.reads(NOTE, listOf("deep_pause", "stop"))
        assertEquals(2, rig.allowed)
        wait(40)
        assertEquals(listOf("deep_pause", "stop"), rig.told)
    }

    @Test
    fun aRecordingNotOfTheHelperIsNobodysToStop() {
        read(5)
        left.reads("", emptyList())
        assertNull(rig.kept)
        rig.recording = Whose.THEIRS
        wait(60)
        stopped()
        assertFalse(left.asks.value)
    }

    private companion object {
        const val NOTE = "/data/local/tmp/efira-mtk-log.abc"
        val STOPS = listOf("stop")
    }
}
