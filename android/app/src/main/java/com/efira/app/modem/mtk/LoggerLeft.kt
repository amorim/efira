package com.efira.app.modem.mtk

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The phone's logger left recording while nobody reads its log. Android may end the helper that started it and that helper's
 * guard at once (modemd/efira-mtkd.c, "What a run leaves to be done"), and the logger, the system's, goes on, after a restart
 * of the phone too. The next helper ends that. Where there is none:
 *  - the log is not wanted (any more) and the shell user is there: [end] has the helper do that and nothing else;
 *  - the shell user is away: this app tells the logger to stop ([Phone.tell]), as far as it was let to while that user was there.
 *    What else the run changed waits for the next helper.
 *
 * Whether a run was ended is seen by the file it is noted in: the guard removes that once the recording is over. While the file
 * lies there the recording goes on, but it may be another by now, begun by hand; the next helper can tell, this app can't. So it
 * acts by itself only where there was no time for that: it has watched all along, or the phone was just started ([restarted]).
 * Otherwise the person is asked ([asks]).
 */
internal class LoggerLeft(private val phone: Phone, private val end: () -> Unit = {}) {
    /**
     * A helper's recording: the file it is noted in, the commands that stop it, and the phone's start it is of. [doubted]: it
     * was left out of sight, and what goes on may be somebody else's.
     */
    data class Run(val note: String, val stops: List<String>, val boot: Int, val doubted: Boolean = false)

    interface Phone {
        /** The run read last; it outlives this process. */
        var kept: Run?

        /** Whether that file lies there; null where this app can't tell. */
        fun there(note: String): Boolean?

        /** The phone's starts so far. */
        fun boot(): Int

        /** Since the last of them, ms. */
        fun now(): Long

        /** Has the shell user let this app command the logger. */
        fun allow()

        /** Whether the logger takes commands from this app. */
        fun obeys(): Boolean

        /** Sends it [commands]; false when it does not take them. Blocks until they are received, unless this process may end first ([leaving]). */
        fun tell(commands: List<String>, leaving: Boolean = false): Boolean

        /** Whether [restarted] is still to be called for this start of the phone. */
        fun due(): Boolean
    }

    private var looked = false

    /** The last reading; the last sign of the run kept, or of the person's word, 0 once this app has looked away; since when the shell user is away, 0 not. */
    private var roundAt = 0L
    private var seenAt = 0L
    private var awayAt = 0L

    /** The run the logger could not be told to stop, and the one the person has had stopped before the logger may have gone on with it. */
    private var refused: Run? = null
    private var unwanted: Run? = null

    private val _asks = MutableStateFlow(false)

    /** The person is to be asked whether the logger may be stopped. */
    val asks: StateFlow<Boolean> = _asks.asStateFlow()

    /** The helper is at work: the file its recording is noted in, empty while it has none, and the commands that stop it. */
    fun reads(note: String, stops: List<String>) = synchronized(ONE) {
        val run = if (note.isEmpty()) null else Run(note, stops, phone.boot())
        seenAt = if (run == null) 0 else phone.now()
        if (run != phone.kept) {
            phone.kept = run
            if (run != null) phone.allow()
        }
    }

    /** A reading, with the log [wanted] and the shell user there ([shell]) or not. */
    fun round(wanted: Boolean, shell: Boolean) = synchronized(ONE) {
        val now = phone.now()
        if (now - roundAt > PAUSE_MS) seenAt = 0
        roundAt = now
        if (shell) {
            awayAt = 0
            // One of before the phone's restart is the helper's now.
            phone.kept?.let { if (it.boot != phone.boot() || !wanted && phone.there(it.note) != true) phone.kept = null }
            if (!looked) {
                looked = true
                if (!wanted) end()
            }
            _asks.value = false
        } else {
            looked = false
            if (awayAt == 0L) awayAt = now
            _asks.value = alone(now)
        }
    }

    /** The helper was at work until the shell user went away, and this app has not looked away since. */
    private fun watched(run: Run): Boolean = run.boot == phone.boot() && seenAt > 0 && awayAt - seenAt <= PAUSE_MS

    /** The shell user is away: stops the recording, once that is due. True where the person is to be asked first. */
    private fun alone(now: Long): Boolean {
        val run = phone.kept ?: return false
        if (phone.there(run.note) != true) {
            phone.kept = null
            return false
        }
        when {
            run == refused -> Unit
            // Put away since the person's word: another may have been begun.
            run == unwanted -> if (seenAt == 0L) phone.kept = null else if (now >= RESUMED_MS) stop(run)
            watched(run) -> if (now - awayAt >= GUARD_MS) stop(run)
            phone.obeys() && !(run.boot != phone.boot() && phone.due()) -> {
                if (!run.doubted) phone.kept = run.copy(doubted = true)
                return true
            }
        }
        return false
    }

    /** [RESUMES_MS] after the phone's start was over, at [over] by [Phone.now]. */
    fun restarted(over: Long) = synchronized(ONE) {
        val run = phone.kept
        if (run != null && !run.doubted && run.boot != phone.boot() && phone.there(run.note) == true && phone.now() - over <= LATE_MS) stop(run)
    }

    /** The person wants the recording ended. Blocks. */
    fun stopNow() = synchronized(ONE) {
        phone.kept?.let { run ->
            if (run.boot != phone.boot() && phone.now() < RESUMED_MS && phone.tell(run.stops)) {
                unwanted = run
                seenAt = phone.now()
            } else stop(run)
        }
        _asks.value = false
    }

    /** The app is closed: a recording it has just seen to be left is stopped now, whether or not a guard is still there. */
    fun leave() = synchronized(ONE) {
        val run = phone.kept
        if (run != null && run != refused && awayAt > 0 && watched(run) && phone.there(run.note) == true) stop(run, leaving = true)
    }

    private fun stop(run: Run, leaving: Boolean = false) {
        if (phone.tell(run.stops, leaving)) phone.kept = null else refused = run
    }

    companion object {
        /** The logger is told one thing at a time: by a reading, or after the phone's start. */
        private val ONE = Any()

        /** A guard that is still there is through within this time. */
        const val GUARD_MS = 30_000L

        /** Between two readings: this app was put away, and the person may have been at the logger. */
        const val PAUSE_MS = 20_000L

        /**
         * From the end of the phone's start until the logger has gone on by itself: up to half a minute on slow phones. A stop that comes
         * before is lost.
         */
        const val RESUMES_MS = 120_000L

        /** The same from the start's beginning, where its end is not known. */
        const val RESUMED_MS = 180_000L

        /** Put off by the phone for longer than this, [restarted] is of no use. */
        const val LATE_MS = 300_000L
    }
}
