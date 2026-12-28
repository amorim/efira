package com.efira.app.modem

/**
 * Whether the GNSS receiver has lost its fix, from its own fixes and its starts and stops; times are elapsed realtime, ms.
 * Android may stop a receiver that has a fix (a phone lying still, a fused provider content with Wi-Fi): that is no loss.
 * [from]: when watching began; [last]: the latest fix, or since when one has been asked for.
 */
class SkyLoss(private val from: Long, private var last: Long) {
    private enum class Receiver { UNKNOWN, ON, RESTING, OFF }

    /** Android tells only the changes, so it is unknown until the first satellites. */
    private var receiver = Receiver.UNKNOWN

    fun fix(at: Long) {
        last = maxOf(last, at)
        receiver = Receiver.ON
    }

    /** The receiver started or listed its satellites. */
    fun on(at: Long) {
        if (receiver == Receiver.RESTING) last = at
        receiver = Receiver.ON
    }

    fun off(at: Long) {
        receiver = if (at - last < REST_MS) Receiver.RESTING else Receiver.OFF
    }

    /** Null until the receiver's state is known; after [UNKNOWN_MS] without a word from it, it isn't running. */
    fun lost(at: Long, enabled: Boolean): Boolean? = when {
        at - last < LOST_MS -> false
        !enabled -> true
        receiver == Receiver.UNKNOWN -> if (at - from < UNKNOWN_MS) null else false
        else -> receiver != Receiver.RESTING
    }

    companion object {
        /** Longer than the gaps under bridges and between houses. */
        const val LOST_MS = 10_000L

        /** A receiver stopped this soon after a fix had it: fixes come once a second. */
        private const val REST_MS = 3_000L
        private const val UNKNOWN_MS = 3_000L
    }
}
