package com.efira.app.modem.sec

/**
 * Tells a modem that sends nothing through its diagnostic port from one without service: both leave a reading without
 * cells. While Android has a SIM on the air, silence is a fault of the reading: its rounds are skipped, and past
 * [LOST_MS] the reading is given up for a fresh session. Off the air the modem may rightly be silent.
 */
internal class DmSilence {
    enum class Step { READ, WAIT, LOST }

    private var since: Long? = null
    private var asksBefore = 0
    private var answersBefore = 0

    /** Whether the modem answered a session asked for in this silence; null while none was. */
    var answered: Boolean? = null
        private set

    /**
     * Called every round: [now] on the uptime clock, ms since the modem's last item ([quiet]), the helper's counts of
     * sessions asked for and answered, and whether a SIM is on the air ([onAir], asked only in a silence).
     */
    fun round(now: Long, quiet: Long, asks: Int, answers: Int, onAir: () -> Boolean): Step {
        if (quiet < QUIET_MS || !onAir()) {
            since = null
            answered = null
            return Step.READ
        }
        val began = since ?: now.also {
            since = it
            asksBefore = asks
            answersBefore = answers
        }
        if (asks > asksBefore) answered = answers > answersBefore
        return if (now - began < LOST_MS) Step.WAIT else Step.LOST
    }

    /** A new helper: its counts and its silence begin anew. */
    fun reset() {
        since = null
        answered = null
    }

    companion object {
        /** Shorter than an item stays current in the decoder, so no reading without cells comes before it. */
        const val QUIET_MS = 3_000L

        /** By then the helper has asked for the session again (8 s), with time for the modem to answer. */
        const val LOST_MS = 15_000L
    }
}
