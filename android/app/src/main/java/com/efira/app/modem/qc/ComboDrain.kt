package com.efira.app.modem.qc

import com.efira.app.modem.ModemJournal
import org.json.JSONObject

/**
 * Band combination logs the DIAG helper has kept since the last one seen here. They have their own ring (a flagship
 * modem writes several hundred packets at once, which overran the signalling ring), read one reply at a time until
 * empty and handed over as one batch, since the lists are rebuilt from each.
 *
 * [ask] sends {"cmd":"combos","since":N} and returns the reply.
 */
internal class ComboDrain(private val ask: (Long) -> JSONObject) {
    private var since = 0L

    /** Logs the kernel dropped before the helper at the last check (-1 unknown), and when combo logs last came. */
    private var dropped = -1
    private var cameAt = 0L

    /** A new helper, whose numbers begin anew. */
    fun forget() {
        since = 0
        dropped = -1
    }

    fun drain(now: Long): List<QcLogRaw> {
        val fresh = ArrayList<QcLogRaw>()
        var lost = -1
        for (turn in 0 until REPLIES) {
            val reply = ask(since)
            val raw = reply.optJSONArray("msgs") ?: break
            for (index in 0 until raw.length()) {
                val item = raw.optJSONObject(index) ?: continue
                val payload = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
                // This ring has its own sequence numbers, separate from the signalling ring's.
                fresh += QcLogRaw(NUMBERS + item.optLong("n"), item.optLong("t"), item.optInt("sim", 1), item.optInt("code"), payload)
            }
            since = reply.optLong("last", since)
            lost = reply.optInt("dropped", -1)
            if (!reply.optBoolean("more")) break
        }
        if (fresh.isNotEmpty()) cameAt = now
        // Logs the kernel dropped before the helper read them, while lists were arriving: why a list comes out short.
        if (lost > dropped && dropped >= 0 && now - cameAt < DROPS_NEAR_MS) {
            ModemJournal.add("Combination lists: the kernel dropped ${lost - dropped} logs on the way (DCI, $lost since the helper began)")
        }
        if (lost >= 0) dropped = lost
        return fresh
    }

    private companion object {
        /** Replies read per round (about 192 KB each): a flagship's whole burst in one or two. */
        const val REPLIES = 48

        /** Sequence numbers start here, clear of the signalling ring's. */
        const val NUMBERS = 1L shl 40

        /** Drops counted within this long after combo logs arrived are attributed to them. */
        const val DROPS_NEAR_MS = 30_000L
    }
}
