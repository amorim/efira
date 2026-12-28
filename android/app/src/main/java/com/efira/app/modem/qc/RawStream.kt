package com.efira.app.modem.qc

import com.efira.app.modem.ModemJournal
import com.efira.app.modem.log.DiagRecord
import org.json.JSONObject

/**
 * Moves a root helper's raw stream (modemd/stream_ring.h: every log, event or frame from its modem, as is) into the
 * modem log while raw DIAG logging is on. Polled once a round, one reply at a time while the helper has more (up to its
 * whole ring, or [ROUND_MS] per round); each reply becomes a [DiagRecord] as is. When turned off, the helper is told
 * once (it re-subscribes to the modem's usual logs); without polls it would also stop by itself after a while. Losses
 * in the helper's ring or the kernel go into the log's journal, so the log records its gaps, and so does the level the
 * helper actually gives: the Qualcomm helper gives the standard set after the modem restarted under everything
 * ("most").
 */
internal class RawStream(private val source: Int) {
    private var since = 0L
    private var on = false
    private var dropped = -1
    private var level = -1
    private var most = 2

    /**
     * One round: [wanted] whether the setting is on, [all] whether to ask for everything the modem has (Qualcomm level
     * 2) instead of the standard set, [sink] where replies go.
     */
    fun pull(helper: HelperLink, wanted: Boolean, all: Boolean, sink: ((DiagRecord) -> Unit)?) {
        if (!wanted || sink == null) {
            if (on) runCatching { helper.request(JSONObject().put("cmd", "diag").put("on", false)) }
            on = false
            level = -1
            // What came after the last reply went with the ring, as wanted: no loss to tell of when it is on again.
            since = 0
            return
        }
        val started = android.os.SystemClock.elapsedRealtime()
        for (turn in 0 until REPLIES) {
            val (line, bytes) = helper.requestBytes(JSONObject().put("cmd", "diag").put("since", since).put("all", all))
            if (!line.optBoolean("ok")) {
                if (!on) ModemJournal.add("Raw DIAG: not read (${line.optString("error")})")
                on = true
                return
            }
            val now = line.optInt("level")
            if (now != level) {
                ModemJournal.add(if (on) "Raw DIAG: level $now" else "Raw DIAG: on, level $now")
                level = now
            }
            on = true
            val mostNow = line.optInt("most", 2)
            if (mostNow < most) ModemJournal.add("Raw DIAG: the modem restarted while everything was recorded; the standard set from here on")
            most = mostNow
            since = line.optLong("last", since)
            val lost = line.optLong("lost")
            if (lost > 0) ModemJournal.add("Raw DIAG: $lost logs lost (the helper's ring ran over before they were read)")
            val kernel = line.optInt("dropped", -1)
            if (kernel > dropped && dropped >= 0) ModemJournal.add("Raw DIAG: the kernel dropped ${kernel - dropped} logs on the way (DCI, $kernel since the helper began)")
            if (kernel >= 0) dropped = kernel
            if (bytes.isNotEmpty()) sink(DiagRecord(System.currentTimeMillis(), source, bytes))
            if (!line.optBoolean("more")) break
            if (android.os.SystemClock.elapsedRealtime() - started > ROUND_MS) break
        }
    }

    private companion object {
        /**
         * Max replies per round (about 1 MB each): the helper's whole ring (32 MB); the rest waits for the next round.
         * With 8, an X52 logging everything while connected (8 MB/s, 15 000 logs) lost 7 % of its logs.
         */
        const val REPLIES = 32

        /** Time limit for reading per round, so modem readings aren't held up long. */
        const val ROUND_MS = 400L
    }
}
