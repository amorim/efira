package com.efira.app.modem.log

import com.efira.app.modem.qc.QcLogRaw

/**
 * Tells signalling a log holds twice: up to 1.9-beta an app that connected to the Shannon helper again wrote the
 * helper's whole ring once more. The same message has everything equal, the helper's number and the arrival in ms too;
 * one the network sent again has a number of its own. Number 0 is no number: such records are never taken for repeats.
 */
internal class SignalRepeats {
    private class Same(val raw: QcLogRaw) {
        override fun hashCode() = (raw.number * 31 + raw.at).hashCode()
        override fun equals(other: Any?) = other is Same && raw.number == other.raw.number && raw.at == other.raw.at &&
            raw.sim == other.raw.sim && raw.code == other.raw.code && raw.tick == other.raw.tick && raw.payload.contentEquals(other.raw.payload)
    }

    private val seen = LinkedHashSet<Same>()

    /** Whether [raw] came already. */
    fun again(raw: QcLogRaw): Boolean {
        if (raw.number == 0L) return false
        if (!seen.add(Same(raw))) return true
        if (seen.size > MOST) seen.iterator().run {
            next()
            remove()
        }
        return false
    }

    private companion object {
        /** Four times the biggest helper ring (1024): other sources' signalling lies between a ring and its repeat. */
        const val MOST = 4096
    }
}
