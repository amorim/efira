package com.efira.app.modem.shizuku

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.SourceKind
import com.efira.app.modem.familyNow
import kotlin.time.Duration.Companion.seconds

/**
 * Samsung's Silent log as the app uses it without root: the phone's own CP logger, started and stopped through its
 * exported receiver, read by a helper from the files it writes (an Exynos: [com.efira.app.modem.sec.ShannonSource], a
 * Qualcomm: [com.efira.app.modem.qc.QualcommLogSource]). The OTP helper enters the one-time code the logger asks for on
 * shipped builds.
 */
object SamsungSilentLog {
    const val PACKAGE = "com.sec.modem.settings"
    const val FOLDER = "/sdcard/log/cp"
    const val LOG_DIR = "/sdcard/log"
    const val OTP_FILE = "/efs/sec_efs/.otp_auth"
    private const val SERVICE_MODE_APP = "com.sec.android.app.servicemodeapp"

    /** How reading the logger goes, for the settings row and the reading flow. */
    sealed interface State {
        data object Off : State
        data object NoShizuku : State
        data object Starting : State
        /** Samsung wants its one-time code in its own service menu before the logger starts. */
        data object NeedsOtp : State
        data object Reading : State
        /** Nothing but the person can start this phone's logger ([com.efira.app.modem.moto.MotoRecorder.byHand]). */
        data object ByHand : State
        /** Only a code from the dialer starts it ([LoggerDial]). */
        data object NeedsDial : State
        /** The logger was stopped elsewhere. */
        data object Stopped : State
        data class Failed(val why: String) : State

        /** For the journal. */
        val word: String get() = when (this) {
            Off -> "off"
            NoShizuku -> "no Shizuku"
            Starting -> "starting"
            NeedsOtp -> "the logger wants the one-time code"
            Reading -> "read"
            ByHand -> "the logger waits for its switch in Developer options"
            NeedsDial -> "the logger waits for the dialer's code"
            Stopped -> "stopped by someone else"
            is Failed -> why
        }
    }

    sealed interface Auth {
        data object Ok : Auth
        data object Locked : Auth
        data class Refused(val detail: String) : Auth
        data class Failed(val detail: String) : Auth
    }

    /** The modem's maker is asked last: that may start a process. */
    fun available(context: Context): Boolean = try {
        Build.MANUFACTURER.equals("samsung", ignoreCase = true) &&
            packageThere(context, PACKAGE) && packageThere(context, SERVICE_MODE_APP) &&
            familyNow().let { it == SourceKind.SHANNON || it == SourceKind.QUALCOMM }
    } catch (_: Throwable) {
        false
    }

    /**
     * Asks the logger to stop, as this app: its receiver is open to any. Nothing happens while it does not record or is
     * stopping already. The files of the run stay for the next helper to remove.
     */
    fun stop(context: Context) {
        context.sendBroadcast(
            Intent("$PACKAGE.cplogging.SilentLog.SILENT_LOG_STOP")
                .setClassName(PACKAGE, "$PACKAGE.cplogging.SilentLogReceiver")
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
        )
    }

    fun unlocked(context: Context): Boolean = runCatching {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        power?.isInteractive == true && keyguard?.isKeyguardLocked != true
    }.getOrDefault(false)

    /** For the debug archive: the logger as the shell user sees it, and its own lines about its starts. */
    fun report(state: State): String = "State: ${state.word}\n\n" + runCatching { ShizukuShell.exec(REPORT, 15_000) }.getOrElse { "error: $it" }

    private val REPORT = """
        echo "dev.silentlog.on [$(getprop dev.silentlog.on)], ro.boot.em.status [$(getprop ro.boot.em.status)]"
        ls -la $OTP_FILE
        dumpsys package $PACKAGE | grep -m 2 -E 'versionName|versionCode'
        ps -A -o USER,PID,NAME | grep -E 'efira-sdmd|efira-qlogd|diag_mdlog|$PACKAGE'
        ls -laR $LOG_DIR | tail -n 40
        logcat -d -b main -v threadtime -s SilentLogReceiver:V SilentLogService:V SilentLog:V CPLoggingService:V | tail -n 200
    """.trimIndent().replace("\n", "; ")

    private fun packageThere(context: Context, name: String): Boolean =
        runCatching { context.packageManager.getPackageInfo(name, 0) }.isSuccess

    /**
     * Runs the one-time authorisation in Samsung's service menu through the shell helper. The screen must be on and
     * unlocked; the assistant setting is restored even when the helper fails or times out.
     */
    suspend fun authorize(context: Context): Auth {
        if (!unlocked(context)) return Auth.Locked
        if (!ShizukuAccess.allowed()) return Auth.Failed("Shizuku is not running or has not allowed the app")
        val old = runCatching { ShizukuShell.run("settings get secure assistant") }.getOrDefault("null").trim()
        val apk = context.applicationInfo.sourceDir.asShellWord()
        val command = "CLASSPATH=$apk exec app_process /system/bin ${SamsungOtpHelper::class.java.name}"
        val answer = try {
            ShizukuShell.run(command, 50.seconds)
        } catch (failure: Exception) {
            return Auth.Failed(failure.message ?: "the authorisation helper stopped")
        } finally {
            runCatching {
                if (old.isEmpty() || old == "null") ShizukuShell.run("settings delete secure assistant")
                else ShizukuShell.run("settings put secure assistant ${old.asShellWord()}")
            }
        }
        val line = answer.lineSequence().lastOrNull { it.startsWith("ok|") || it.startsWith("error|") }
        if (line?.startsWith("ok|") == true) {
            ModemJournal.add("Samsung's log: the one-time code is taken")
            return Auth.Ok
        }
        ModemJournal.add("Samsung's log: the one-time code is not entered: ${answer.trim().takeLast(1_200)}")
        if (line == null) return Auth.Failed(answer.takeLast(200))
        val parts = line.split('|', limit = 3)
        val detail = parts.getOrNull(2).orEmpty()
        return when (parts.getOrNull(1).orEmpty()) {
            "locked" -> Auth.Locked
            "refused", "otp", "no_key", "dialog", "input", "result", "file" -> Auth.Refused(detail)
            else -> Auth.Failed(detail.ifEmpty { "the authorisation helper failed" })
        }
    }
}
