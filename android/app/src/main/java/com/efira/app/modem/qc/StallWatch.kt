package com.efira.app.modem.qc

/**
 * Tells a DIAG stream that stopped from a quiet modem. A modem moving data logs every block, so seconds without a single
 * log while the phone receives mobile data mean the logs are not getting through: the phone's diag-router serves all its
 * readers from one queue and stops reading the modem while one of them cannot keep up. Nothing is measured then, though
 * the helper's sums are 0. Used from the reading thread only.
 */
internal class StallWatch {
    /** Uptime of the last log before the stall; 0 while logs come. */
    private var since = 0L

    val stalled: Boolean get() = since != 0L

    /**
     * Called for each of the helper's answers: [now] on the uptime clock, [quiet] ms without a log (null if unknown), mobile
     * data received, kbit/s (null if unknown), and whether a SIM is [onCell] (LTE or NR). A stall outlasts the transfer: it
     * ends with the next log.
     */
    fun round(now: Long, quiet: Long?, receivedKbps: Int?, onCell: Boolean): Boolean {
        if (quiet == null || quiet < QUIET_MS) since = 0L
        else if (since == 0L && onCell && (receivedKbps ?: 0) >= LEAST_KBPS) since = now - quiet
        return stalled
    }

    /** How long the stall has lasted, ms; 0 without one. */
    fun lasted(now: Long): Long = if (since == 0L) 0L else now - since

    companion object {
        /** Beside a transfer the longest silence of a working stream is under 1 s. */
        const val QUIET_MS = 1_200L

        /** Enough data for blocks in every radio frame or so; background trickle stays below. */
        const val LEAST_KBPS = 1_000
    }
}
