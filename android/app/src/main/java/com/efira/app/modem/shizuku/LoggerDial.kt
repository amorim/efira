package com.efira.app.modem.shizuku

import android.content.ComponentName
import android.content.Context
import android.telecom.TelecomManager
import com.efira.app.modem.ModemJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Turns the logger of older Xiaomi firmware on and off by the dialer's code, which nothing but the phone's dialer may send. The
 * dialer is opened with the code but for its last star, and that star is pressed on its own keypad: a code filled in whole is
 * not taken, nor is a star typed as a key. Then the app is brought back.
 *
 * Where the star is not found, or the shell user may not press it (a switch in Xiaomi's Developer options), the user does.
 */
internal class LoggerDial(
    private val shell: (command: String, timeoutMs: Long) -> String,
    private val dialer: () -> String?,
    /** The app's own page, "package/class". */
    private val app: String,
    private val spots: Spots,
    /** Tells the user to press the star. */
    private val hint: () -> Unit,
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val rest: (Long) -> Unit = Thread::sleep,
) {
    /** Where the star was last time, for a dialer and a screen: looking for it takes seconds. */
    interface Spots {
        val any: Boolean
        operator fun get(screen: String): Pair<Int, Int>?
        operator fun set(screen: String, at: Pair<Int, Int>)
    }

    constructor(context: Context, hint: () -> Unit) : this(
        shell = ShizukuShell::exec,
        dialer = { context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage },
        app = context.packageManager.getLaunchIntentForPackage(context.packageName)?.component?.flattenToString()
            ?: ComponentName(context.packageName, "com.efira.app.MainActivity").flattenToString(),
        spots = StoredSpots(context),
        hint = hint,
    )

    private val lock = Mutex()
    private val busy = MutableStateFlow(false)

    /** The dialer is open for it. */
    val dialing: StateFlow<Boolean> = busy.asStateFlow()

    /** [anew]: off first, for the logger to take another mask. [back]: to the app, else to the home screen. Whether it is as wanted. */
    suspend fun turn(on: Boolean, anew: Boolean = false, back: Boolean = true): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            busy.value = true
            try {
                val done = (!anew || dial(false)) && dial(on)
                ModemJournal.add("The phone's logger: ${if (on) "started" else "stopped"} by the dialer's code: ${if (done) "yes" else "no"}")
                leave(back)
                done
            } catch (failure: IOException) {
                ModemJournal.add("The phone's logger: the dialer's code failed: ${failure.message}")
                false
            } finally {
                busy.value = false
            }
        }
    }

    /** It has gone without the user's hand before. */
    val byItself: Boolean get() = spots.any

    /**
     * Stops the logger and goes to the home screen, by a command that outlives this app: closed from the recent apps, it is ended
     * at once. False where the star has not been found yet: nothing is done then.
     */
    fun stopAndLeave(): Boolean = try {
        val dialer = dialer()
        val at = dialer?.let { spots[screen(it)] }
        if (at == null) false
        else {
            shell("setsid sh -c '${leaving(dialer, at)}' >/dev/null 2>&1 &", COMMAND_MS)
            true
        }
    } catch (_: IOException) {
        false
    }

    /** What the keypad's place depends on: the screen's size and density, the text size, the way of navigation, the dialer's version. */
    private fun screen(dialer: String): String = shell(
        "dumpsys window displays 2>/dev/null | grep -m 1 -oE 'init=.* app=[0-9x]+'; settings get system font_scale; settings get secure navigation_mode; " +
            "pm list packages --show-versioncode $dialer 2>/dev/null | grep -F 'package:$dialer '; true",
        COMMAND_MS,
    ).lines().joinToString(" ").let { "$dialer $it" }

    private fun dial(on: Boolean): Boolean {
        if (records() == on) return true
        // init passes over the start of a recorder that still ends.
        if (on) shell("for i in $(seq 1 ${ENDS_S * 5}); do [ -z \"$(pidof diag_mdlog)\" ] && break; sleep 0.2; done", (ENDS_S + 5) * 1000L)
        val dialer = dialer() ?: throw IOException("no dialer")
        for (first in listOf(true, false)) {
            shell(open(dialer), COMMAND_MS)
            if (!until(OPENS_MS) { front(dialer) }) return byHand(dialer, on)
            val screen = screen(dialer)
            val known = spots[screen].takeIf { first }
            val at = known ?: star(shell(LOOK, LOOK_MS)) ?: break
            // Looking took a while: what is in front now gets the tap.
            if (known != null) rest(KEYPAD_MS)
            if (!front(dialer) || !pressed(at)) break
            if (until(TAKES_MS) { records() == on }) {
                spots[screen] = at
                return true
            }
            if (known == null) break
        }
        return byHand(dialer, on)
    }

    private fun pressed(at: Pair<Int, Int>): Boolean = try {
        shell("input tap ${at.first} ${at.second}", COMMAND_MS)
        true
    } catch (_: IOException) {
        false
    }

    /** The user presses the star, or leaves the dialer. */
    private fun byHand(dialer: String, on: Boolean): Boolean {
        if (!front(dialer)) return records() == on
        hint()
        until(BY_HAND_MS) { records() == on || !front(dialer) }
        return records() == on
    }

    /** The logger's app says what it does in a window of its own, over the dialer or over what came after it. */
    private fun leave(back: Boolean) {
        val dialer = dialer()
        repeat(LEAVES) {
            var shown = ""
            // Between two windows there is none in front.
            until(OPENS_MS) { shell(FRONT, COMMAND_MS).also { shown = it }.contains('/') }
            if ("$LOGGER_APP/" !in shown && (dialer == null || "$dialer/" !in shown)) return
            shell(
                if (back) "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f $BROUGHT_BACK -n $app" else "input keyevent KEYCODE_HOME",
                COMMAND_MS,
            )
            rest(SETTLES_MS)
        }
    }

    /** The property is empty after a boot. */
    private fun records(): Boolean = shell("getprop $PROPERTY", COMMAND_MS) == "true"

    private fun front(dialer: String): Boolean = "$dialer/" in shell(FRONT, COMMAND_MS)

    private fun until(ms: Long, met: () -> Boolean): Boolean {
        val end = clock() + ms
        while (!met()) {
            if (clock() >= end) return false
            rest(STEP_MS)
        }
        return true
    }

    private class StoredSpots(context: Context) : Spots {
        private val prefs = context.getSharedPreferences("logger_dial", Context.MODE_PRIVATE)
        override val any: Boolean get() = prefs.all.isNotEmpty()
        override fun get(screen: String): Pair<Int, Int>? =
            prefs.getString(screen, null)?.split(' ')?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 2 }?.let { it[0] to it[1] }

        override fun set(screen: String, at: Pair<Int, Int>) = prefs.edit().putString(screen, "${at.first} ${at.second}").apply()
    }

    companion object {
        /** `*#*#995995#*#*` but for the last star. */
        private const val CODE = "*%23*%23995995%23*%23"
        private const val PROPERTY = "debug.offline_log.enable"
        private const val LOGGER_APP = "com.bsp.catchlog"
        private const val FRONT = "dumpsys window | grep mCurrentFocus"
        private const val FILE = "/data/local/tmp/efira-dial.xml"
        private const val LOOK = "uiautomator dump $FILE >/dev/null 2>&1; cat $FILE; rm -f $FILE"

        /** FLAG_ACTIVITY_NEW_TASK and FLAG_ACTIVITY_RESET_TASK_IF_NEEDED, as a launcher's: the app as it was left. */
        private const val BROUGHT_BACK = "0x10200000"
        private const val ENDS_S = 12
        private const val COMMAND_MS = 6_000L
        private const val OPENS_MS = 4_000L
        private const val LOOK_MS = 15_000L
        private const val TAKES_MS = 2_500L

        /** The dialer is in front before its keypad has come to rest. */
        private const val KEYPAD_MS = 300L
        private const val BY_HAND_MS = 60_000L
        private const val STEP_MS = 80L
        private const val LEAVES = 4
        private const val SETTLES_MS = 350L

        private val NODE = Regex("<node [^>]*>")
        private val STAR = Regex("""resource-id="[^"]*:id/star"|(?:text|content-desc)="\*"""")
        private val BOUNDS = Regex("""bounds="\[(\d+),(\d+)]\[(\d+),(\d+)]"""")

        private fun open(dialer: String) = "am start -a android.intent.action.DIAL -d \"tel:$CODE\" -p $dialer"

        /** Without a single quote in it: it goes into a pair of them. */
        internal fun leaving(dialer: String, at: Pair<Int, Int>) = """
            F() { $FRONT | grep -q "$dialer/"; }
            ${open(dialer)}
            for i in $(seq 1 40); do F && break; sleep 0.1; done
            for tap in 1 2; do
              sleep 0.3; F && input tap ${at.first} ${at.second}
              for i in $(seq 1 18); do [ "$(getprop $PROPERTY)" = true ] || break 2; sleep 0.1; done
            done
            for i in $(seq 1 15); do F && input keyevent KEYCODE_HOME; $FRONT | grep -v "$dialer/" | grep -v "$LOGGER_APP/" | grep -q / && break; sleep 0.2; done
        """.trimIndent()

        /** The middle of the keypad's star on a dumped screen. */
        internal fun star(screen: String): Pair<Int, Int>? = NODE.findAll(screen).map { it.value }.firstOrNull { STAR.containsMatchIn(it) }
            ?.let(BOUNDS::find)?.destructured?.let { (left, top, right, bottom) -> (left.toInt() + right.toInt()) / 2 to (top.toInt() + bottom.toInt()) / 2 }
    }
}
