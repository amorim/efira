package com.efira.app.modem.mtk

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import com.efira.app.modem.mtk.MediatekSource.Companion.systemProperty
import com.efira.app.modem.shizuku.ShizukuShell
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone's own logger (emdlogger) as this firmware has it: the app it is started through, the folders it may write the
 * modem's log to and what starting it takes. Where the folders come from and who may read them: modemd/efira-mtkd.c,
 * "The logger's own files".
 */
internal data class MtkLogger(
    /** Its app; null where the maker left it out: the log is then begun by hand in the maker's own menu. */
    val app: String?,
    /** The folders its log may be in, the likeliest first; "*" stands for a memory card's name. */
    val folders: List<String>,
    /** Its own name for the public storage it writes to by default. */
    val public: String? = null,
    /** It warns the person on the screen before it writes there, and can't be told to use the closed folder instead. */
    val asks: Boolean = false,
    /** Its app has a page where a filter is chosen. */
    val picks: Boolean = false,
    /**
     * Its name for a public storage it can be told to use for one recording. Without that page a filter can only be named
     * beside a log there, which it asks the person about first.
     */
    val lends: String? = null,
) {
    /** What the helper is told of it. */
    val arguments: List<String> get() = buildList {
        for (folder in folders) { add("-follow"); add(folder) }
        add("-logger"); add(app ?: "none")
        if (app != null && !picks) add("-no-choice")
        if (public != null) { add("-public"); add(public) }
        if (asks) add("-asks")
        if (lends != null) { add("-lends"); add(lends) }
    }

    /** Whether the app is there for this user. */
    enum class Presence { HERE, OFF, REMOVED }

    companion object {
        /** From Android 10 on, and before. */
        const val CURRENT = "com.debug.loggerui"
        const val OLDER = "com.mediatek.mtklogger"

        private const val STORAGE = "/storage/emulated/0"
        /** Samsung's daemon writes there whatever its app shows; which of the two is its version's. */
        private val SAMSUNG = listOf("$STORAGE/log/cp/mdlog1", "$STORAGE/log/cp")

        /** The app's own folders on the system's partitions: there even when it was removed for the user. */
        private val INSTALLED = mapOf(
            CURRENT to listOf("/system_ext/app/DebugLoggerUI", "/system/system_ext/app/DebugLoggerUI", "/system/app/DebugLoggerUI"),
            OLDER to listOf("/system/app/MTKLogger"),
        )

        /** The logger's config in the order its app looks for it; one maker lays its own over it. */
        private val CONFIGS = listOf("/oppo_engineering", "/oppo_version", "/oppo_product", "/system_ext", "/system").map { "$it/etc/mtklog-config.prop" }

        /**
         * The logger started through [app] on Android [sdk] with the firmware's [config]; [pinned]: the storage the daemon
         * of a retail build is held to (ro.vendor.customer_logpath, from Android 12 on); [version]: of the app, empty if it
         * is not known. Null where there is no way to it.
         */
        fun of(app: String?, sdk: Int, samsung: Boolean, config: String, pinned: String, version: String = ""): MtkLogger? {
            val samsungs = if (samsung) SAMSUNG else emptyList()
            return when (app) {
                CURRENT -> {
                    val public = publicStorage(config, sdk)
                    val page = picks(version, sdk)
                    MtkLogger(
                        app,
                        samsungs + listOf("${pinned.trimEnd('/').ifEmpty { "/data" }}/debuglogger/mdlog1", "$STORAGE/debuglogger/mdlog1", "/storage/*/debuglogger/mdlog1"),
                        public, asks = (public != null || samsung) && sdk >= Build.VERSION_CODES.S, picks = page,
                        lends = "device_storage".takeIf { !page && !samsung && sdk < Build.VERSION_CODES.S },
                    )
                }
                OLDER -> MtkLogger(app, samsungs + listOf("/sdcard/mtklog/mdlog1", "/storage/*/mtklog/mdlog1"))
                else -> if (samsung) MtkLogger(null, samsungs) else null
            }
        }

        /** The public storage the logger is set to in [config]; null for the closed folder. Without a word of it Android 10's uses the public one. */
        internal fun publicStorage(config: String, sdk: Int): String? =
            when (Regex("(?m)^\\s*mtklog_path\\s*=\\s*(\\S+)").find(config)?.groupValues?.get(1)?.lowercase()) {
                "internal_sd", "device_storage" -> "device_storage"
                "external_sd", "portable_storage" -> "portable_storage"
                null -> if (sdk <= Build.VERSION_CODES.Q) "device_storage" else null
                else -> null
            }

        /** The page came with version 6.1, Android 12's; 6.0 of Android 10 and 11 has none. */
        internal fun picks(version: String, sdk: Int): Boolean {
            val (major, minor) = Regex("^(\\d+)\\.(\\d+)").find(version)?.destructured ?: return sdk >= Build.VERSION_CODES.S
            return major.toInt() > 6 || (major.toInt() == 6 && minor.toInt() >= 1)
        }

        fun find(context: Context): MtkLogger? = of(
            app(context)?.first, Build.VERSION.SDK_INT, Build.MANUFACTURER.equals("samsung", ignoreCase = true),
            config = CONFIGS.firstNotNullOfOrNull { path -> runCatching { File(path).readText() }.getOrNull() }.orEmpty(),
            pinned = systemProperty("ro.vendor.customer_logpath"), version = version(context).orEmpty(),
        )

        private fun version(context: Context): String? = app(context)?.let { (name, _) ->
            runCatching { context.packageManager.getPackageInfo(name, PackageManager.MATCH_UNINSTALLED_PACKAGES).versionName }.getOrNull()
        }

        /** The logger's app and whether it is there for this user: one that is, before one that was turned off or removed. */
        fun app(context: Context): Pair<String, Presence>? = listOf(CURRENT, OLDER)
            .mapNotNull { name -> presence(context, name)?.let { name to it } }
            .minByOrNull { it.second }

        private fun presence(context: Context, name: String): Presence? {
            val info = runCatching { context.packageManager.getApplicationInfo(name, PackageManager.MATCH_UNINSTALLED_PACKAGES) }.getOrNull()
            return when {
                info != null && info.flags and ApplicationInfo.FLAG_INSTALLED != 0 -> if (info.enabled) Presence.HERE else Presence.OFF
                info != null || INSTALLED.getValue(name).any { File(it).exists() } -> Presence.REMOVED
                else -> null
            }
        }

        /** Gives this user the logger's app back, as the shell user. Throws with what the phone said. */
        @Throws(IOException::class)
        fun bringBack(context: Context) {
            val (name, presence) = app(context) ?: throw IOException("this phone has no logger")
            if (presence == Presence.REMOVED) ShizukuShell.exec("cmd package install-existing --user 0 $name")
            if (!here(context)) ShizukuShell.exec("pm enable --user 0 $name")
            if (!here(context)) throw IOException("the phone keeps it turned off")
        }

        /** The package manager may tell of a change a moment late. */
        private fun here(context: Context): Boolean {
            repeat(10) {
                if (app(context)?.second == Presence.HERE) return true
                Thread.sleep(100)
            }
            return false
        }

        /**
         * Whether the shell user lacks what the logger asks of whoever sends it a command: some makers take permissions
         * from that user until a switch in Developer options is on.
         */
        fun shellHeldBack(context: Context): Boolean {
            val packages = context.packageManager
            val asked = receiver(context)?.second ?: return false
            val shell = "com.android.shell"
            return runCatching { packages.getApplicationInfo(shell, 0) }.isSuccess && packages.checkPermission(asked, shell) != PackageManager.PERMISSION_GRANTED
        }

        /** What takes the logger's commands, and the permission it asks of whoever sends one; null where the app can't be found. */
        private fun receiver(context: Context): Pair<ComponentName, String?>? {
            val name = app(context)?.first ?: return null
            val receiver = ComponentName(name, "$name.framework.LogReceiver")
            return runCatching { receiver to context.packageManager.getReceiverInfo(receiver, 0).permission }.getOrNull()
        }

        /** Whether the logger takes commands from this app itself. */
        fun obeys(context: Context): Boolean {
            val (_, asked) = receiver(context) ?: return false
            return asked == null || context.checkSelfPermission(asked) == PackageManager.PERMISSION_GRANTED
        }

        /** Gives this app the permission for that, as the shell user. Throws with what the phone said. */
        @Throws(IOException::class)
        fun allow(context: Context) {
            val (_, asked) = receiver(context) ?: throw IOException("the logger's app is not there")
            val said = asked?.let { ShizukuShell.exec("pm grant ${context.packageName} $it 2>&1") }
            if (!obeys(context)) throw IOException(said?.lineSequence()?.firstOrNull { "xception" in it || "rror" in it }?.trim()?.take(200) ?: "$asked is not given")
        }

        /** Sends the logger [commands] as this app, one after the other; [wait]: each once the one before was received. */
        fun tell(context: Context, commands: List<String>, wait: Boolean) {
            val (receiver, _) = receiver(context) ?: return
            val orders = commands.map {
                Intent("${receiver.packageName}.ADB_CMD").setComponent(receiver).putExtra("cmd_name", it).putExtra("cmd_target", MODEM_LOG)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
            if (!wait) return orders.forEach(context::sendBroadcast)
            // Not told on the main thread, which may be waiting for this one.
            val told = HandlerThread("efira-mtk-told").apply { start() }
            for (order in orders) {
                val received = CountDownLatch(1)
                val receipt = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) = received.countDown()
                }
                context.sendOrderedBroadcast(order, null, receipt, Handler(told.looper), 0, null, null)
                received.await(RECEIVED_MS, TimeUnit.MILLISECONDS)
            }
            told.quitSafely()
        }

        /** Of the logs its app has. */
        private const val MODEM_LOG = 2
        private const val RECEIVED_MS = 3_000L

        /**
         * On a retail build the logger's app starts its service only with these on, and otherwise waits in a dialog. Android 17
         * tells apps they are off whatever they are, so the shell user is asked too; on where nobody can tell. Blocks.
         */
        fun developerOptions(context: Context): Boolean {
            val name = Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
            if (Settings.Global.getInt(context.contentResolver, name, 0) != 0) return true
            val told = runCatching { ShizukuShell.exec("settings get global $name") }.getOrNull() ?: return true
            return told == "1"
        }

        /** The logger does not start while the modem is off. */
        fun airplane(context: Context): Boolean = Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

        /** All of that in a line, for the debug archive. */
        fun describe(context: Context): String {
            val app = app(context)
            val logger = find(context)
            return listOf(
                app?.let { "${it.first} ${version(context) ?: "?"} ${it.second.name.lowercase()}" } ?: "no app",
                "public storage ${logger?.public ?: "no"}", "warns ${if (logger?.asks == true) "yes" else "no"}",
                "filter page ${if (logger?.picks == true) "yes" else "no"}",
                "pinned to ${systemProperty("ro.vendor.customer_logpath").ifEmpty { "nothing" }}",
                "developer options ${if (developerOptions(context)) "on" else "off"}", "airplane mode ${if (airplane(context)) "on" else "off"}",
                "shell ${if (shellHeldBack(context)) "held back" else "allowed"}", "this app ${if (obeys(context)) "allowed" else "not allowed"}",
            ).joinToString()
        }
    }
}
