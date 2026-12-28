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

    /** The logger, one the dialer's code starts, has to be started anew for what is wanted of it now. */
    val redial: StateFlow<Boolean> get() = NEVER

    /** The logger records for this app: it is to be stopped with it. */
    val records: Boolean get() = false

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

    private companion object {
        val NEVER = MutableStateFlow(false)
    }
}

/**
 * The helper that follows Samsung's Silent log: started and stopped as it is wanted, left for a while after a failure, and
 * what it says of the logger as [state].
 *
 * The logger is the system's and records on until it is told to stop. That is the task of the helper's guard, the shell
 * user's too; but when Android's debugging service restarts (debugging or the USB mode switched, Wi-Fi gone under wireless
 * debugging) it ends all its processes at once: Shizuku, the helper and the guard. The app is left then, and
 * [stopLogger] does it.
 */
internal class SilentLogFollow(
    private val helper: HelperLink,
    /** A new helper began: what is counted from its messages begins anew. */
    private val fresh: () -> Unit,
    /** Asks the logger to stop, without the shell user. */
    private val stopLogger: () -> Unit = {},
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    /** The next reading, given Android's latest; null while there is nothing to show. */
    private val round: (Reading?) -> Reading?,
) {
    private val log = MutableStateFlow<SamsungSilentLog.State>(SamsungSilentLog.State.Off)
    val state: StateFlow<SamsungSilentLog.State> = log.asStateFlow()
    val reads: Boolean get() = log.value == SamsungSilentLog.State.Reading

    private val anew = MutableStateFlow(false)
    val redial: StateFlow<Boolean> = anew.asStateFlow()
    val records: Boolean get() = ours

    private var up = false
    private var againAt = 0L

    /** The logger records for this app: its helper started it, and has not been told to go since. */
    @Volatile
    private var ours = false

    /**
     * When to stop the logger from here, 0 for not: Shizuku went while it was [ours]. A guard that is still there stops it
     * at once, and the logger takes two stops at the same moment for a stop and a start, so this one comes later.
     */
    private var stopAt = 0L

    fun told(state: SamsungSilentLog.State) {
        if (log.value == state) return
        log.value = state
        ModemJournal.add("The phone's logger: ${state.word}")
    }

    /** Takes the "log" of a reply; false while the logger is not on its way. */
    fun follows(reply: JSONObject): Boolean {
        val log = reply.optString("log")
        ours = (log == "starting" || log == "reading") && !reply.optBoolean("joined")
        anew.value = log == "reading" && reply.optBoolean("redial")
        when (log) {
            "dial" -> told(SamsungSilentLog.State.NeedsDial)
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
            if (stopAt != 0L || ours && !allowed()) stopDeserted()
            ours = false
            stop()
            told(SamsungSilentLog.State.Off)
        }
    }.flowOn(Dispatchers.IO)

    internal fun next(latest: Reading?, allowed: () -> Boolean, wanted: () -> Boolean): Reading? {
        val now = clock()
        val shell = allowed()
        if (ours && !shell) {
            ours = false
            stopAt = now + GUARD_MS
        }
        if (stopAt != 0L && now >= stopAt) stopDeserted()
        if (!wanted()) {
            ours = false
            stop()
            told(SamsungSilentLog.State.Off)
            againAt = 0
            return null
        }
        if (!shell) {
            stop()
            told(SamsungSilentLog.State.NoShizuku)
            return null
        }
        if (!up && (now < againAt || !start(now))) return null
        return try {
            round(latest)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            failed(failure, clock())
            null
        }
    }

    private fun stopDeserted() {
        stopAt = 0
        ModemJournal.add("The phone's logger: Shizuku went, so the app stops it itself")
        runCatching(stopLogger)
    }

    private fun start(now: Long): Boolean {
        told(SamsungSilentLog.State.Starting)
        return try {
            helper.ensure()
            up = true
            // This helper ends what the one before it left.
            ours = false
            stopAt = 0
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
        anew.value = false
        runCatching { helper.stop() }
    }

    fun startAgain() {
        Thread { runCatching { helper.request(JSONObject().put("cmd", "log_start")) } }.start()
    }

    internal companion object {
        /** Pause before a helper that failed is started again. */
        const val AGAIN_MS = 30_000L

        /** The guard's own stop is with the logger within this. */
        const val GUARD_MS = 5_000L
    }
}
