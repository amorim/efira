package com.efira.app.modem.shizuku

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/**
 * Whether a log of the modem that is wanted waits for Shizuku. Started as the shell user, Shizuku ends with the phone's
 * restart, and starts by itself afterwards only on a trusted Wi-Fi network.
 */
internal class ShizukuAway(
    private val comesMs: Long = COMES_MS,
    /** Called once each time it is found away. */
    private val found: () -> Unit,
) {
    private val _shown = MutableStateFlow(false)

    /** To be told to the person now. */
    val shown: StateFlow<Boolean> = _shown.asStateFlow()

    /** Not told again until Shizuku has been there once more. */
    fun putOff() {
        _shown.value = false
    }

    /** [waits]: whether the log waits for Shizuku; null while nothing is read, which changes nothing. */
    suspend fun follow(waits: Flow<Boolean?>) {
        waits.filterNotNull().distinctUntilChanged().collectLatest { away ->
            if (away) {
                delay(comesMs)
                found()
            }
            _shown.value = away
        }
    }

    companion object {
        /** Shizuku's service reaches the app a little after its start. */
        const val COMES_MS = 4_000L

        /** What [follow] takes, out of a reader's state: [off] is not reading, [without] is reading without Shizuku. */
        fun waits(wanted: Boolean, off: Boolean, without: Boolean): Boolean? = when {
            !wanted -> false
            off -> null
            else -> without
        }
    }
}
