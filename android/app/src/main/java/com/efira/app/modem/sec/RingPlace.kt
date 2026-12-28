package com.efira.app.modem.sec

import org.json.JSONObject

/**
 * The app's place in the helper's ring of signalling (modemd/efira-sdmd.c, "l3"). It outlives a connection: one made
 * again to the same helper goes on from it, or the whole ring would be read twice. Each helper process numbers its
 * messages from 1, and the modem hands a new one thousands of kept messages in its first second, so its numbers may be
 * past the old place at once: the process is told by its pid.
 */
internal class RingPlace {
    private var last = 0L
    private var pid = 0

    /** The reply with what came after the last one; [ask] sends {"cmd":"l3","since":N}. */
    fun next(ask: (Long) -> JSONObject): JSONObject {
        var reply = ask(last)
        val from = reply.optInt("pid", pid)
        if (from != pid) {
            pid = from
            if (last > 0) {
                last = 0
                reply = ask(0)
            }
        }
        last = reply.optLong("last", last)
        return reply
    }
}
