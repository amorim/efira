package com.efira.app.modem.shizuku

import android.os.SystemClock
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Reading
import com.efira.app.modem.qc.HelperLink
import com.efira.app.modem.sec.withLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONObject

/** A modem read out of Samsung's Silent log without root: an Exynos's or a Qualcomm's. */
interface SilentLogSource {
    var onLogs: ((List<com.efira.app.modem.qc.QcLogRaw>) -> Unit)?
    var onDiag: ((com.efira.app.modem.log.DiagRecord) -> Unit)?
    val logState: StateFlow<SamsungSilentLog.State>
    val readsLog: Boolean

    /**
     * [base]'s readings while [wanted] is false, Shizuku is not allowed or the helper has not started; the modem's own
     * figures once the log is read, as they come.
     */
    fun overShell(base: Flow<Reading>, allowed: () -> Boolean, wanted: () -> Boolean): Flow<Reading>

    /** The one-time code has been taken: the logger is asked to start now, whether or not the shell user can see that. */
    fun startLogAgain()
    fun shutdown()

    /** The helper's newest log payloads for the debug archive; null where it keeps none. */
    fun raws(): String? = null
}

/**
 * The helper that follows Samsung's Silent log: started and stopped as it is wanted, left for a while after a failure, and
 * what it says of the logger as [state].
 */
internal class SilentLogFollow(
    private val helper: HelperLink,
    /** A new helper began: what is counted from its messages begins anew. */
    private val fresh: () -> Unit,
    /** The next reading, given Android's latest; null while there is nothing to show. */
    private val round: (Reading?) -> Reading?,
) {
    private val log = MutableStateFlow<SamsungSilentLog.State>(SamsungSilentLog.State.Off)
    val state: StateFlow<SamsungSilentLog.State> = log.asStateFlow()
    val reads: Boolean get() = log.value == SamsungSilentLog.State.Reading

    private var up = false
    private var againAt = 0L

    fun told(state: SamsungSilentLog.State) {
        if (log.value == state) return
        log.value = state
        ModemJournal.add("Samsung's log: ${state.word}")
    }

    /** Takes the "log" of a reply; false while the logger is not on its way. */
    fun follows(reply: JSONObject): Boolean {
        when (reply.optString("log")) {
            "otp" -> told(SamsungSilentLog.State.NeedsOtp)
            "failed" -> told(SamsungSilentLog.State.Failed(reply.optString("why").ifEmpty { "the logger did not start" }))
            "stopped", "off" -> told(SamsungSilentLog.State.Stopped)
            "starting" -> {
                told(SamsungSilentLog.State.Starting)
                return true
            }
            "reading" -> {
                told(SamsungSilentLog.State.Reading)
                return true
            }
            else -> return true
        }
        return false
    }

    fun over(base: Flow<Reading>, allowed: () -> Boolean, wanted: () -> Boolean): Flow<Reading> = flow {
        try {
            emitAll(base.withLog { latest -> next(latest, allowed, wanted) })
        } finally {
            stop()
            told(SamsungSilentLog.State.Off)
        }
    }.flowOn(Dispatchers.IO)

    private fun next(latest: Reading?, allowed: () -> Boolean, wanted: () -> Boolean): Reading? {
        if (!wanted()) {
            stop()
            told(SamsungSilentLog.State.Off)
            againAt = 0
            return null
        }
        if (!allowed()) {
            stop()
            told(SamsungSilentLog.State.NoShizuku)
            return null
        }
        val now = SystemClock.elapsedRealtime()
        if (!up && (now < againAt || !start(now))) return null
        return try {
            round(latest)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            failed(failure, SystemClock.elapsedRealtime())
            null
        }
    }

    private fun start(now: Long): Boolean {
        told(SamsungSilentLog.State.Starting)
        return try {
            helper.ensure()
            up = true
            fresh()
            againAt = 0
            true
        } catch (failure: Exception) {
            failed(failure, now)
            false
        }
    }

    private fun failed(failure: Exception, now: Long) {
        stop()
        againAt = now + AGAIN_MS
        told(SamsungSilentLog.State.Failed(failure.message ?: failure.javaClass.simpleName))
    }

    private fun stop() {
        if (!up) return
        up = false
        runCatching { helper.stop() }
    }

    fun startAgain() {
        Thread { runCatching { helper.request(JSONObject().put("cmd", "log_start")) } }.start()
    }

    private companion object {
        /** Pause before a helper that failed is started again. */
        const val AGAIN_MS = 30_000L
    }
}
