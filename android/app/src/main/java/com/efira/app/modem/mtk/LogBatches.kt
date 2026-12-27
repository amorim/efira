package com.efira.app.modem.mtk

import com.efira.app.modem.Reading
import org.json.JSONObject
import kotlin.math.abs

/**
 * Rounds over a modem log that comes in batches: the phone's logger gives its memory out every 2.5 s, each batch some 2.3 s
 * after its last record was made, and between two of them the helper's records stand still. So what a round shows is never
 * of its own moment ([Reading.Cells.held]). The one after a new batch brings the batch's seconds as readings of their own
 * ([Reading.Cells.past]), each at the time the modem made its records: those inside, which the helper kept as it read the
 * batch ("past"), [stepMs] of the log's time apart, and the batch's end.
 *
 * [ask] is a request to the helper.
 */
internal class LogBatches(private val ask: (JSONObject) -> JSONObject, private val stepMs: () -> Long) {
    /** The log's moment at the last round, wall ms, and the records of then: the helper does not say them again ("unless"). */
    private var stoodAt = 0L
    private var stoodWith: JSONObject? = null

    /** Android's readings of the last seconds: each second of the log goes with what Android said then. */
    private val shown = ArrayDeque<Reading.Cells>()

    /** The number of the last second taken from the helper. */
    private var taken = 0L

    /** A new helper, or a log that is not in batches. */
    fun forget() {
        stoodAt = 0
        stoodWith = null
        taken = 0
        shown.clear()
    }

    /** [reading] with the answer to [records] on it, as [cells] puts it there. */
    fun round(reading: Reading.Cells, records: JSONObject, cells: (Reading.Cells, JSONObject) -> Reading.Cells): Reading.Cells {
        val said = ask(if (stoodWith != null) records.put("unless", stoodAt) else records)
        val reply = stoodWith?.takeIf { said.optBoolean("same") } ?: said
        val now = momentOf(reply)
        val taken = reading.snapshot.takenAt
        // Set back, the phone's clock leaves nothing to go by.
        if (taken < (shown.lastOrNull()?.snapshot?.takenAt ?: taken)) shown.clear()
        if (taken != shown.lastOrNull()?.snapshot?.takenAt) shown += reading
        if (shown.size > SHOWN_MOST) shown.removeFirst()
        val past = if (abs(now - stoodAt) <= SAME_MS) emptyList() else (secondsUpTo(now) + reply).map { second ->
            val at = momentOf(second)
            val then = shown.lastOrNull { it.snapshot.takenAt <= at + NEAR_MS } ?: shown.first()
            cells(then.copy(snapshot = then.snapshot.copy(takenAt = at)), second)
        }
        stoodAt = now
        stoodWith = reply
        // The batch's end goes into the session before what is on the screen, so it is not the later of the two.
        return cells(reading.copy(snapshot = reading.snapshot.copy(takenAt = maxOf(taken, now + 1))), reply).copy(past = past, held = true)
    }

    /** Whether the next batch comes within [waitMs]; returns as soon as it has been read. */
    fun comes(waitMs: Long): Boolean =
        stoodAt > 0 && waitMs > 0 && ask(JSONObject().put("cmd", "await").put("unless", stoodAt).put("wait", waitMs)).optBoolean("came")

    /** The seconds inside the batches read since the last round, oldest first; those after [now] wait for the next one. */
    private fun secondsUpTo(now: Long): List<JSONObject> {
        val request = JSONObject().put("cmd", "past").put("since", taken).put("step", stepMs().coerceAtLeast(LEAST_STEP_MS))
        val list = runCatching { ask(request) }.getOrNull()?.optJSONArray("past") ?: return emptyList()
        return (0 until list.length()).mapNotNull(list::optJSONObject).filter { momentOf(it) < now }.onEach { taken = maxOf(taken, it.optLong("number")) }
    }

    companion object {
        /**
         * The moment a reply's ages are counted to, wall ms, as the messages' own times are. By the clock on the wall the
         * last records of a log that stands still would be measured anew at every reading.
         */
        fun momentOf(reply: JSONObject): Long = reply.optLong("now").takeIf { it > 0 } ?: System.currentTimeMillis()

        /** Two moments within this are one: the helper makes them of two clocks. */
        private const val SAME_MS = 5L
        private const val LEAST_STEP_MS = 500L

        /** How far after a second the reading may be shown that it goes with. */
        private const val NEAR_MS = 300L

        /** The seconds of a batch go back 5 s, at readings down to 0.25 s apart. */
        private const val SHOWN_MOST = 32
    }
}
