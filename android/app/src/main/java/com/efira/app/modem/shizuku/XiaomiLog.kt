package com.efira.app.modem.shizuku

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.efira.app.modem.SourceKind
import com.efira.app.modem.familyNow
import com.efira.app.modem.moto.MotoPace
import com.efira.app.modem.qc.QualcommLogSource
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Xiaomi's own logger of a Qualcomm modem, without root. The helper (modemd/xiaomi_logger.h) has it started and stopped as the
 * firmware allows ([Way]), gives it the app's mask and reads its files as they grow.
 */
object XiaomiLog {
    private const val PACKAGE = "com.xiaomi.mtb"
    private const val WAKE = "xiaomi.intent.action.ONLY_FOR_WAKEUP_MTB"
    private const val SET = "xiaomi.intent.action.DIAG_LOG_STATUS_SET"
    private const val MODULE = "BC_DIAG_LOG_STATUS_SET_MODULE"
    private const val STATE = "BC_DIAG_LOG_STATUS_SET_STATE"
    private const val CATCHLOG = "com.bsp.catchlog"
    private const val CATCHLOG_RECEIVER = "$CATCHLOG.CatchLogReceiver"
    private const val CATCHLOG_CODE_RECEIVER = "$CATCHLOG.CatBroadcastReceiver"
    private const val PREFS = "xiaomi_log"
    private const val TAKES = "takes"

    /** Who starts the logger, with what the helper is told of it. */
    enum class Way(val arguments: List<String>) {
        /**
         * The modem test app, a part of the system, on a request from any app: Android 16's firmware and a few of 15's. The
         * version does not tell, the app's code does.
         */
        REQUEST(listOf("-xiaomi")),

        /** The "catch log" app, versions 1.0–1.4, on a request too. */
        CATCHLOG(listOf("-xiaomi", "-catchlog")),

        /** The same app, versions 9–13: only on a code from the dialer ([LoggerDial]). */
        DIAL(listOf("-xiaomi", "-dial")),
    }

    fun available(context: Context): Boolean = way(context) != null

    /** Null: not a Xiaomi with a Qualcomm modem and such a logger. */
    fun way(context: Context): Way? = try {
        if (!Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) null
        else (if (takesRequests(context)) Way.REQUEST else catchlog(context))?.takeIf { familyNow() == SourceKind.QUALCOMM }
    } catch (_: Throwable) {
        null
    }

    private fun catchlog(context: Context): Way? {
        val receivers = runCatching { context.packageManager.getPackageInfo(CATCHLOG, PackageManager.GET_RECEIVERS) }.getOrNull()?.receivers ?: return null
        return catchlog(receivers.filter { it.exported && it.permission == null }.map { it.name })
    }

    /** By the [receivers] of its that anyone may send to. */
    internal fun catchlog(receivers: List<String>): Way? = when {
        CATCHLOG_RECEIVER in receivers -> Way.CATCHLOG
        CATCHLOG_CODE_RECEIVER in receivers -> Way.DIAL
        else -> null
    }

    /** Looked up once for each version of the test app. */
    private fun takesRequests(context: Context): Boolean {
        val app = runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.getOrNull() ?: return false
        val version = "${app.longVersionCode}/${app.lastUpdateTime}/${Build.VERSION.INCREMENTAL}"
        val kept = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        kept.getString(TAKES, null)?.let { if (it.substringAfter(' ') == version) return it.startsWith("yes") }
        val takes = ZipFile(app.applicationInfo?.sourceDir ?: return false).use { apk ->
            apk.entries().asSequence().filter { it.name.endsWith(".dex") }.any { dex -> apk.getInputStream(dex).use { has(it, SET) } }
        }
        kept.edit().putString(TAKES, (if (takes) "yes " else "no ") + version).apply()
        return takes
    }

    /** Whether [text] is anywhere in [stream]. */
    internal fun has(stream: InputStream, text: String): Boolean {
        val wanted = text.toByteArray()
        val bytes = ByteArray(1 shl 16)
        var kept = 0
        while (true) {
            val read = stream.read(bytes, kept, bytes.size - kept)
            if (read < 0) return false
            val end = kept + read
            for (at in 0..end - wanted.size) if (wanted.indices.all { bytes[at + it] == wanted[it] }) return true
            kept = minOf(end, wanted.size - 1)
            System.arraycopy(bytes, end - kept, bytes, 0, kept)
        }
    }

    /**
     * Asks for the logger's stop as this app, once Shizuku is gone. Twice: the test app hears it only after it has been woken,
     * and a state it already has is passed over. One started by the dialer's code stays on until the app is opened again.
     */
    fun stop(context: Context) {
        when (way(context)) {
            Way.REQUEST -> {}
            Way.CATCHLOG -> return repeat(2) {
                context.sendBroadcast(
                    Intent("com.efira.action.MODEM_LOG", Uri.parse("android_secret_code://995995")).setClassName(CATCHLOG, CATCHLOG_RECEIVER)
                        .putExtra("extra_action", "stop").putExtra("extra_is_toast", false).putExtra("extra_is_catch_284", false)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
                )
                Thread.sleep(CATCHLOG_DEAF_MS)
            }
            else -> return
        }
        send(context, Intent(WAKE))
        repeat(2) {
            Thread.sleep(ASK_MS)
            send(context, Intent(SET).putExtra(MODULE, "modem").putExtra(STATE, false))
        }
    }

    private fun send(context: Context, intent: Intent) =
        context.sendBroadcast(intent.setPackage(PACKAGE).addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES))

    /** For the debug archive: the logger as the shell user sees it. */
    fun report(context: Context, state: SamsungSilentLog.State): String {
        fun version(name: String) = runCatching { context.packageManager.getPackageInfo(name, 0).versionName }.getOrNull() ?: "not there"
        return "State: ${state.word}\nWay: ${way(context)}\nTest app: ${version(PACKAGE)}\nCatch log: ${version(CATCHLOG)}\n\n" + runCatching { ShizukuShell.exec(REPORT, 15_000) }.getOrElse { "error: $it" }
    }

    internal val REPORT = """
        echo "debug.offline_log.enable [$(getprop debug.offline_log.enable)], module [$(getprop debug.offline_log.module)], start [$(getprop init.svc.diag_mdlog_start)], stop [$(getprop init.svc.diag_mdlog_stop)]"
        ps -A -o USER,PID,ARGS | grep -E 'efira-qlogd|diag_mdlog|$PACKAGE|$CATCHLOG' | grep -v grep
        cat /data/local/tmp/efira-xiaomi-log
        ls -laR /sdcard/Xiaomi/diag_logs /sdcard/diag_logs 2>&1 | tail -n 40
        ls -la /vendor/etc/modem 2>&1 | grep -i diag
        grep diag_mdlog_start /vendor/etc/init/hw/init.qcom.rc
        logcat -d -v threadtime -s Diag_Lib:V MtbUtils-QCOM:V MtbApp-QCOM:V CatBroadcastReceiver:V CatchLogHelper:V ModemCodeHandler:V | tail -n 120
    """.trimIndent().replace("\n", "; ")

    private const val ASK_MS = 400L

    /** The "catch log" app passes over a request that comes this soon after another. */
    private const val CATCHLOG_DEAF_MS = 3_200L
}

/** The helper's reader of Xiaomi's logger, and how that keeps up ([pace]). */
internal class XiaomiLogSource(context: Context, reader: QualcommLogSource) : SilentLogSource by reader {
    private val pace = MotoPace(android.os.SystemClock::elapsedRealtime)
    private var round = 0

    init {
        reader.onFresh = pace::pause
        reader.onStats = { reply ->
            if (round++ % BATTERY_ROUNDS == 0) pace.battery(MotoPace.battery(context))
            if (reply.optString("log") == "reading") pace.saw(reply.optLong("logs"), reply.optDouble("rate", 0.0)) else pace.pause()
        }
    }

    fun paceReport(): String = pace.report()

    private companion object {
        const val BATTERY_ROUNDS = 10
    }
}
