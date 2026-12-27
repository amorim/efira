package com.efira.app.modem.shizuku

import com.efira.app.modem.Reading
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

/**
 * Android's readings, each through [show]; while the modem's log is followed ([live]), one at each [news] from it instead,
 * no sooner than [rateMs] after the last: Android itself asks the modem every 2 s at most. Between Android's own the last of
 * them is shown again with the log's newest cells, at the time of showing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<Reading>.pacedByLog(
    news: ReceiveChannel<Unit>, rateMs: () -> Long, live: () -> Boolean, clock: () -> Long = System::currentTimeMillis, show: suspend (Reading) -> Reading,
): Flow<Reading> = flow {
    coroutineScope {
        val base = this@pacedByLog.buffer(Channel.RENDEZVOUS).produceIn(this)
        var last: Reading.Cells? = null
        var heardAt = 0L
        var shownAt = 0L
        var due = false
        while (true) {
            var next: Reading? = null
            val open = select {
                base.onReceiveCatching { got ->
                    val reading = got.getOrNull()
                    if (reading == null) {
                        got.exceptionOrNull()?.let { throw it }
                        return@onReceiveCatching false
                    }
                    last = reading as? Reading.Cells
                    heardAt = clock()
                    if (last != null && live() && shownAt > 0) due = true else next = reading
                    true
                }
                if (due) {
                    onTimeout((shownAt + rateMs() - clock()).coerceIn(0, rateMs())) {
                        due = false
                        next = last?.let { it.copy(snapshot = it.snapshot.copy(takenAt = clock())) }
                        true
                    }
                } else {
                    news.onReceive {
                        // Android's own cells grow old where it stopped answering: then nothing is shown as now.
                        due = last != null && live() && clock() - heardAt < BASE_MS
                        true
                    }
                }
            }
            if (!open) break
            val reading = next ?: continue
            shownAt = clock()
            due = false
            emit(show(reading))
        }
    }
}

private const val BASE_MS = 10_000L
