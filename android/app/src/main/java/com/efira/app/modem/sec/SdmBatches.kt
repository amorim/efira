package com.efira.app.modem.sec

import com.efira.app.modem.Reading
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import org.json.JSONObject

/**
 * Asks the helper that reads Samsung's Silent log files (modemd/silent_log.h) a round at a time. The logger writes every
 * 0.7–3.2 s and the helper's figures stand still in between: such a round has nothing to decode. A round after a write
 * also brings the moments inside it, each once.
 *
 * [ask] is a request to the helper.
 */
internal class SdmBatches(private val ask: (JSONObject) -> JSONObject) {
    /** The log's moment at the last write seen, wall ms; 0 before the first. */
    private var stoodAt = 0L

    /** The number of the last inner moment taken from the helper. */
    private var taken = 0L

    /** The reading made of the last write, as rounds until the next one show it. */
    var shown: Reading.Cells? = null

    /** [stands]: nothing was written since the last round. [past]: "state" replies of moments before [reply]'s, oldest first. */
    class Round(val reply: JSONObject, val stands: Boolean, val past: List<JSONObject>)

    /** A new helper, whose numbers begin anew. */
    fun forget() {
        stoodAt = 0
        taken = 0
        shown = null
    }

    /** One round; with nothing new the helper holds the answer back up to [waitMs]. */
    fun round(waitMs: Long = 0): Round {
        val request = JSONObject().put("cmd", "state")
        // Without a reading of the last write its items are needed again.
        if (stoodAt > 0 && shown != null) {
            request.put("unless", stoodAt)
            if (waitMs > 0) request.put("wait", waitMs)
        }
        val reply = ask(request)
        val now = reply.optLong("now")
        if (reply.optBoolean("same")) return Round(reply, stands = true, past = emptyList())
        // Asked for before the first write too: the helper keeps them only while they are.
        val past = momentsBefore(now)
        stoodAt = now
        return Round(reply, stands = false, past = past)
    }

    /** Those of a write read since the state was asked for wait for the next round. */
    private fun momentsBefore(now: Long): List<JSONObject> {
        val list = ask(JSONObject().put("cmd", "past").put("since", taken).put("step", STEP_MS)).optJSONArray("past") ?: return emptyList()
        return (0 until list.length()).mapNotNull(list::optJSONObject)
            .filter { it.optLong("now") < now }
            .onEach { taken = maxOf(taken, it.optLong("number")) }
    }

    private companion object {
        /**
         * Between two moments inside a write. Most reports come once a second, 0.8 s apart at the least: each is in one of
         * them. The levels of the 5G cells come eleven times a second under load, two of them are enough for a chart.
         */
        const val STEP_MS = 500L
    }
}

/** Under the shortest time between two writes (0.28 s on an Exynos 2200): a round that did not wait for one is no loop. */
private const val LEAST_ROUND_MS = 100L

/**
 * These readings with those of a log in their place: [round], given the latest of these, waits for the log's next write and
 * gives its reading, null while the log is not read. The writes set the pace then; without them these readings do.
 */
internal fun Flow<Reading>.withLog(round: (Reading?) -> Reading?): Flow<Reading> = flow {
    coroutineScope {
        val base = this@withLog.conflate().produceIn(this)
        var last = base.receiveCatching()
        while (!last.isClosed) {
            val began = System.nanoTime()
            val read = round(last.getOrNull())
            emit(read ?: last.getOrThrow())
            delay(LEAST_ROUND_MS - (System.nanoTime() - began) / 1_000_000)
            // Only cells make the next round wait for a write; anything else would come again at once.
            last = if (read is Reading.Cells) base.tryReceive().takeIf { it.isSuccess || it.isClosed } ?: last else base.receiveCatching()
        }
        last.exceptionOrNull()?.let { throw it }
    }
}
