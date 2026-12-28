package com.efira.app.modem.moto

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.efira.app.BuildConfig
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.familyNow
import com.efira.app.modem.mtk.MediatekSource
import com.efira.app.modem.qc.QualcommLogSource
import com.efira.app.modem.shizuku.SamsungSilentLog
import com.efira.app.modem.shizuku.ShizukuShell
import com.efira.app.modem.shizuku.SilentLogSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * The modem recorder of a Motorola with a Qualcomm modem, without root. Motorola's log service ([MotoExtLog.Link]) starts
 * and stops it (`vendor.diag_mdlog`), with a profile of logs from the firmware; its files in [LOGS] belong to the group
 * `log`, which the shell user is in, and the SELinux policy of newer firmware lets the shell read them. So the helper reads
 * them as they grow (modemd/efira-qlogd.c, -watch): a piece each 0.3 s.
 *
 * Without that service the recorder has one more switch, «Enable verbose vendor logging» in Android's Developer options:
 * Motorola's dumpstate module sets the same property with it ([byHand]). The default profile is recorded then.
 *
 * What is recorded is the firmware's fullest profile, whether or not the raw log is saved: the one with next to no text
 * traces (`1_NR_LTE_PPT_Logmask_V2_csm`, on a signature 27) writes as much in other logs, and has no calls, 2G or 3G.
 *
 * The service keeps its choice in a property that outlives a restart of the phone: a recording is ended by this app, by
 * the helper's guard when the app is killed ([MotoLogEnd]), or after a restart ([Restarted]).
 */
internal class MotoRecorder(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    /** The log service is not on this phone: the person starts and stops the recorder. */
    val byHand: Boolean = !MotoExtLog.available(context)

    private val _problem = MutableStateFlow<String?>(null)

    /** Why the service does not record; null while it does, and while it is not asked. */
    val problem: StateFlow<String?> = _problem.asStateFlow()

    /** What the helper sees of the recorder. */
    @Volatile
    var seen: () -> SamsungSilentLog.State = { SamsungSilentLog.State.Off }

    private val pace = MotoPace(SystemClock::elapsedRealtime)

    private var job: Job? = null
    private var leaving: Job? = null
    private var link: MotoExtLog.Link? = null
    private var wanted = false

    /** The reader's answer: how the log moves on. */
    fun reads(reply: JSONObject) {
        if (reply.optString("log") == "reading") pace.saw(reply.optLong("logs"), reply.optDouble("rate", 0.0)) else pace.pause()
    }

    /** A new reader began. */
    fun readsAnew() = pace.pause()

    /** Asked at every reading: whether the log is wanted. */
    @Synchronized
    fun turn(on: Boolean) {
        if (byHand) return
        leaving?.cancel()
        leaving = null
        if (!on) {
            stop(tidily = true)
            return
        }
        wanted = true
        if (job?.isActive == true) return
        val before = job
        job = scope.launch(Dispatchers.IO) {
            before?.join()
            record()
        }
    }

    /** The readings have ended; they may begin again soon. */
    @Synchronized
    fun leave() {
        if (job?.isActive != true) return
        leaving?.cancel()
        leaving = scope.launch {
            delay(LEAVE_MS)
            stop()
        }
    }

    /** The service is told before this returns: the process may be ended right after. [tidily]: the app goes on, and has the files deleted. */
    @Synchronized
    fun stop(tidily: Boolean = false) {
        if (!wanted) return
        wanted = false
        _problem.value = null
        val told = link?.let(::end) == true
        job?.cancel()
        if (tidily && told) {
            val before = job
            job = scope.launch(Dispatchers.IO) {
                before?.join()
                sweep()
            }
        }
    }

    private suspend fun record() {
        var failures = 0
        while (true) {
            val link = MotoExtLog.Link(context)
            try {
                MotoExtLog.grant(context)
                link.bind()
                if (!begin(link, config(PROFILE, FILE_MB, FILES))) return
                follow { failures = 0; _problem.value = null }
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (failure: Exception) {
                val why = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
                if (_problem.value != why) ModemJournal.add("Motorola's log service: $why")
                _problem.value = why
            } finally {
                pace.pause()
                end(link)
                link.close()
            }
            delay(minOf(++failures * AGAIN_MS, AGAIN_MOST_MS))
        }
    }

    /** Returns when the recorder has been gone for a while: someone else has stopped it, or it did not start. */
    private suspend fun follow(reads: () -> Unit) {
        var gone = 0
        var round = 0
        while (gone * LOOK_MS < GONE_MS) {
            delay(LOOK_MS)
            if (round++ % BATTERY_ROUNDS == 0) pace.battery(MotoPace.battery(context))
            when (seen()) {
                SamsungSilentLog.State.Reading -> { gone = 0; reads() }
                SamsungSilentLog.State.Stopped, is SamsungSilentLog.State.Failed -> gone++
                else -> Unit
            }
        }
    }

    /** For the debug archive: how the recorder keeps up. */
    fun paceReport(): String = pace.report()

    @Synchronized
    private fun begin(link: MotoExtLog.Link, config: String, sweeping: Boolean = false): Boolean {
        if (wanted == sweeping) return false
        runs = true
        mark(context, true)
        link.send(MotoExtLog.ACTION_REGISTER, config)
        this.link = link
        return true
    }

    @Synchronized
    private fun end(link: MotoExtLog.Link): Boolean {
        if (!marked(context)) return false
        val told = runCatching { link.send(MotoExtLog.ACTION_UNREGISTER, KIND) }.isSuccess
        if (told) {
            mark(context, false)
            runs = false
        }
        this.link = null
        return told
    }

    /** The recorder deletes its oldest file for each it begins past the number given, so it is given a short run into small ones. */
    private suspend fun sweep() {
        val link = MotoExtLog.Link(context)
        try {
            link.bind()
            delay(ENDED_MS)
            if (!begin(link, config(PROFILE, 1, 2), sweeping = true)) return
            delay(SWEEP_MS)
        } catch (failure: IOException) {
            ModemJournal.add("Motorola's log service: the last recording is not deleted: ${failure.message}")
        } finally {
            end(link)
            link.close()
        }
    }

    /** After a restart of the phone, or an update of this app, the recorder goes on by itself. On only while a recording is ([mark]). */
    class Restarted : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
            MotoLogEnd.end(context, goAsync())
        }
    }

    companion object {
        private const val LOGS = "/data/vendor/diag_mdlog/logs"

        /** The recorder's files; in a debug build a stand-in's too: `setprop debug.efira.motorecorder <folder>`. */
        fun logs(): String = stand() ?: LOGS
        private fun stand(): String? = if (BuildConfig.DEBUG) MediatekSource.systemProperty("debug.efira.motorecorder").ifEmpty { null } else null

        /** The firmware's fullest profile: 5G, LTE, 3G, 2G, calls, and text traces that keep the modem's buffer moving. */
        private const val PROFILE = "QC_default.cfg"

        /** Read within 20 s of being written even at 5 MB/s, and no more than 100 MB left behind. */
        private const val FILE_MB = 25
        private const val FILES = 4

        private const val KIND = "{\"type\":\"qcom\"}"
        private const val RUNS = "recorder_runs"

        private const val LOOK_MS = 1_000L
        private const val GONE_MS = 15_000L
        private const val BATTERY_ROUNDS = 10
        private const val AGAIN_MS = 5_000L
        private const val AGAIN_MOST_MS = 60_000L
        private const val LEAVE_MS = 5_000L

        /** A stop takes the recorder 7 s. */
        private const val ENDED_MS = 9_000L
        private const val SWEEP_MS = 9_000L

        /** A recording goes on that this process began. */
        @Volatile
        private var runs = false

        internal fun config(profile: String, megabytes: Int, files: Int) =
            "{\"type\":\"qcom\",\"mask\":\"$profile\",\"maxLogFileSize\":$megabytes,\"numDiagLogFiles\":$files}"

        /** The modem's maker is asked last: that may start a process. */
        fun available(context: Context): Boolean =
            stand() != null || Build.MANUFACTURER.equals("motorola", ignoreCase = true) && (MotoExtLog.available(context) || switchHere()) && familyNow() == SourceKind.QUALCOMM

        /** Motorola's own dumpstate module, by its start script: every app may read those. */
        private fun switchHere(): Boolean =
            runCatching { File("/vendor/etc/init").list().orEmpty().any { "dumpstate" in it && "moto" in it } }.getOrDefault(false)

        /** For the debug archive: the recorder as the shell user sees it, its files, and its own lines. */
        fun report(state: SamsungSilentLog.State): String = "State: ${state.word}\n\n" + runCatching { ShizukuShell.exec(REPORT, 15_000) }.getOrElse { "error: $it" }

        private val REPORT = """
            id; getenforce
            cat /vendor/etc/diag_mdlog/default.opts; ls /vendor/etc/diag_mdlog
            ls -ln /data/vendor/diag_mdlog; cat /data/vendor/diag_mdlog/user3.opts
            ls -ln $LOGS | tail -n 40
            ps -A -o USER,PID,NAME | grep -E 'diag|mdlog|extlog|efira-qlogd'
            logcat -d -v threadtime | grep -iE 'ExtFeedbackApp|Diag_Lib|diag_mdlog' | tail -n 200
        """.trimIndent().replace("\n", "; ")

        private fun kept(context: Context) = context.getSharedPreferences("moto_log", Context.MODE_PRIVATE)
        private fun marked(context: Context) = kept(context).getBoolean(RUNS, false)

        private fun mark(context: Context, runs: Boolean) {
            kept(context).edit().putBoolean(RUNS, runs).commit()
            runCatching {
                context.packageManager.setComponentEnabledSetting(
                    ComponentName(context, Restarted::class.java),
                    if (runs) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }

        /** Ends a recording whose process was killed, crashed, was updated or went with the phone's restart. */
        suspend fun endLeft(context: Context) {
            if (runs || !marked(context)) return
            val link = MotoExtLog.Link(context)
            try {
                link.bind()
                // Begun meanwhile, it is that one's to end.
                if (runs) return
                link.send(MotoExtLog.ACTION_UNREGISTER, KIND)
                mark(context, false)
            } catch (failure: IOException) {
                ModemJournal.add("Motorola's log service: a recording left running is not ended: ${failure.message}")
            } finally {
                link.close()
            }
        }
    }
}

/** A Motorola's modem read out of its recorder's files: the recorder goes with the reading. */
internal class MotoLogSource(private val reader: QualcommLogSource, private val recorder: MotoRecorder, scope: CoroutineScope) : SilentLogSource by reader {
    init {
        recorder.seen = { reader.logState.value }
        reader.onStats = recorder::reads
        reader.onFresh = recorder::readsAnew
    }

    fun paceReport(): String = recorder.paceReport()

    override val logState: StateFlow<SamsungSilentLog.State> =
        combine(reader.logState, recorder.problem) { read, problem -> shown(read, problem, recorder.byHand) }.stateIn(scope, SharingStarted.Eagerly, SamsungSilentLog.State.Off)

    override fun overShell(base: Flow<Reading>, allowed: () -> Boolean, wanted: () -> Boolean): Flow<Reading> =
        reader.overShell(base, allowed, wanted)
            .onEach { recorder.turn(wanted() && allowed()) }
            .onCompletion { recorder.leave() }

    override fun shutdown() {
        recorder.stop()
        reader.shutdown()
    }

    companion object {
        /** The helper's word, and why the recorder does not run: the service's reason, or that it is the person's to start. */
        internal fun shown(reader: SamsungSilentLog.State, problem: String?, byHand: Boolean): SamsungSilentLog.State = when {
            reader == SamsungSilentLog.State.Reading || reader == SamsungSilentLog.State.NoShizuku || reader == SamsungSilentLog.State.Off -> reader
            byHand -> SamsungSilentLog.State.ByHand
            problem == null -> reader
            else -> SamsungSilentLog.State.Failed(problem)
        }
    }
}
