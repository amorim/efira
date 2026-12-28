package com.efira.app.modem.mtk

import android.app.ActivityManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.moto.MotoExtLog
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** [LoggerLeft]'s side of the phone. */
internal class LoggerAlone(private val context: Context) : LoggerLeft.Phone {
    private val store get() = context.getSharedPreferences("mtk_logger_left", Context.MODE_PRIVATE)

    override var kept: LoggerLeft.Run?
        get() = store.run {
            getString(NOTE, null)?.let { LoggerLeft.Run(it, getString(STOPS, null).orEmpty().split('\n'), getInt(BOOT, 0), getBoolean(DOUBTED, false)) }
        }
        set(run) {
            store.edit().apply {
                if (run == null) clear()
                else putString(NOTE, run.note).putString(STOPS, run.stops.joinToString("\n")).putInt(BOOT, run.boot).putBoolean(DOUBTED, run.doubted)
            }.commit()
            wake(run != null)
        }

    /** The folder is the shell user's: a name can be looked up there, not the names be listed. */
    override fun there(note: String): Boolean? = try {
        Os.stat(note)
        true
    } catch (failure: ErrnoException) {
        if (failure.errno == OsConstants.ENOENT) false else null
    }

    override fun boot(): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    override fun now(): Long = SystemClock.elapsedRealtime()

    override fun obeys(): Boolean = MtkLogger.obeys(context)

    override fun allow() {
        if (obeys() || !asking.compareAndSet(false, true)) return
        thread(name = "efira-mtk-allow", isDaemon = true) {
            val said = runCatching { MtkLogger.allow(context) }.exceptionOrNull()?.message
            asking.set(false)
            ModemJournal.add("MediaTek: " + if (said == null) "this app may stop the phone's logger by itself from now on" else "this app may not stop the phone's logger by itself: $said")
        }
    }

    override fun tell(commands: List<String>, leaving: Boolean): Boolean {
        val told = obeys()
        if (told) MtkLogger.tell(context, commands, wait = !leaving)
        ModemJournal.add(
            "MediaTek: the phone's logger went on recording without Shizuku; " +
                if (told) "told to stop by this app (${commands.joinToString()})" else "this app may not stop it",
        )
        return told
    }

    override fun due(): Boolean =
        context.getSystemService(JobScheduler::class.java)?.getPendingJob(JOB)?.let { now() - it.extras.getLong(OVER) <= LoggerLeft.LATE_MS } == true

    /** Whether this app hears of the phone's next start. */
    private fun wake(on: Boolean) {
        runCatching {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, Restarted::class.java),
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    /** After a restart of the phone the logger's app has it go on recording, some time after this. On only while a run is kept. */
    class Restarted : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
            val phone = LoggerAlone(context.applicationContext)
            val run = phone.kept
            if (run == null || phone.there(run.note) != true) {
                phone.kept = null
                return
            }
            if (run.doubted || late(context)) return
            runCatching {
                context.getSystemService(JobScheduler::class.java)?.schedule(
                    JobInfo.Builder(JOB, ComponentName(context, Stop::class.java))
                        // The deadline alone wakes a phone whose screen is off, and may itself come later by 3/4 of its time.
                        .setMinimumLatency(LoggerLeft.RESUMES_MS).setOverrideDeadline(LoggerLeft.RESUMES_MS + 5_000)
                        .setExtras(PersistableBundle().apply { putLong(OVER, phone.now()) })
                        .build(),
                )
            }
        }

        /** An app held back in the background, or stopped by the person, is told of the phone's start only once it is opened, which may be hours after. */
        private fun late(context: Context): Boolean =
            MotoExtLog.seen(context) || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
    }

    class Stop : JobService() {
        override fun onStartJob(params: JobParameters): Boolean {
            thread(name = "efira-mtk-restarted") {
                runCatching { LoggerLeft(LoggerAlone(applicationContext)).restarted(params.extras.getLong(OVER)) }
                jobFinished(params, false)
            }
            return true
        }

        override fun onStopJob(params: JobParameters): Boolean = false
    }

    private companion object {
        const val NOTE = "note"
        const val STOPS = "stops"
        const val BOOT = "boot"
        const val DOUBTED = "doubted"
        const val OVER = "over"
        const val JOB = 0x6d746b

        val asking = AtomicBoolean()
    }
}
