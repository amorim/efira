package com.efira.app.modem.qc

/**
 * Whether the modem answers requests for its files (EFS over DIAG). One that doesn't costs the helper seconds per
 * request, and the state of a SIM's locks takes several files: after [FIRST_TRIES] unanswered ones they are left out for
 * [AWAY_MS], then one more is tried. A modem that answered before is given [TRIES] in a row: a request may be lost.
 */
internal class FilesWatch(private val now: () -> Long) {
    private var answered = false
    private var unanswered = 0
    private var lastAt = 0L

    /** The modem replied, with a file or an errno. */
    @Synchronized
    fun answered() {
        answered = true
        unanswered = 0
    }

    @Synchronized
    fun unanswered() {
        unanswered++
        lastAt = now()
    }

    /** Not to be asked now for what a page can do without. */
    val away: Boolean
        @Synchronized get() = unanswered >= (if (answered) TRIES else FIRST_TRIES) && now() - lastAt < AWAY_MS

    /** The modem restarted: what it did before says nothing. */
    @Synchronized
    fun reset() {
        unanswered = 0
    }

    companion object {
        const val FIRST_TRIES = 2
        const val TRIES = 4
        const val AWAY_MS = 60_000L
    }
}
