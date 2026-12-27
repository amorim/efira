package com.efira.app.modem.qc

import org.json.JSONObject

/**
 * Signalling the DIAG helper has kept after a sequence number, read one reply at a time until it has no more.
 *
 * The helper keeps signalling, random access logs and modem events in one ring of 192 and returns at most [PER_REPLY]
 * per reply (efira-diagd, `diag_keep.h`). Read once a round, a burst would wait for later rounds: an attach on an
 * SM8850 wrote 118 per second and held about 144 back for 3 s, 48 short of overrunning the ring, and during an attach
 * rounds stretch to 2 s (X52: 47 in one). So the helper is asked again while replies come
 * full, up to [REPLIES] times (twice the ring).
 */
internal object SignallingDrain {
    /** Max logs the helper returns in one reply (L3_REPLY). */
    const val PER_REPLY = 48

    /** Max replies read per round, so a helper that keeps writing can't stall the round. */
    const val REPLIES = 8

    /** [logs] oldest first; [last] the number to ask from next; [overwritten] how many the ring overwrote unread. */
    class Drained(val logs: List<QcLogRaw>, val last: Long, val overwritten: Long)

    /** [drain] of the DIAG helper's ring. */
    fun drain(since: Long, ask: (Long) -> JSONObject): Drained? = drain(since, REPLIES, ask)

    /**
     * Everything kept after [since], in [replies] at the most; [ask] sends {"cmd":"l3","since":N} and returns the reply.
     * Null when the first reply has no messages (the helper refused): the round continues as if not asked.
     */
    fun drain(since: Long, replies: Int, ask: (Long) -> JSONObject): Drained? {
        var next = since
        var overwritten = 0L
        val logs = ArrayList<QcLogRaw>()
        for (turn in 0 until replies) {
            val reply = ask(next)
            val raw = reply.optJSONArray("msgs") ?: if (turn == 0) return null else break
            for (index in 0 until raw.length()) {
                val item = raw.optJSONObject(index) ?: continue
                val number = item.optLong("n")
                // Ahead of the number asked from: the ring wrapped before these were read. (Behind it: a restarted
                // helper counts from 1, nothing lost.)
                if (index == 0 && next > 0 && number > next + 1) overwritten += number - next - 1
                val payload = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
                logs += QcLogRaw(number, item.optLong("t"), item.optInt("sim", 1), item.optInt("code"), payload)
            }
            val last = reply.optLong("last", next)
            val more = raw.length() >= PER_REPLY && last != next
            next = last
            if (!more) break
        }
        return Drained(logs, next, overwritten)
    }
}
