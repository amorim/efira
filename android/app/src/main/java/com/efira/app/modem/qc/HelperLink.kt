package com.efira.app.modem.qc

import org.json.JSONObject

/** A running helper (modemd/) and how it is spoken to: one JSON line each way. */
internal interface HelperLink {
    /** Connects to the helper, starting it if needed; an IOException when it can't be. */
    fun ensure()

    fun request(body: JSONObject): JSONObject

    /** [request] returning the raw JSON reply line. */
    fun requestLine(body: JSONObject): String = request(body).toString()

    /** A request whose reply line is followed by as many bytes as its "bytes" says. */
    fun requestBytes(body: JSONObject): Pair<JSONObject, ByteArray>

    fun close()

    /** Ends the helper. */
    fun stop()
}
