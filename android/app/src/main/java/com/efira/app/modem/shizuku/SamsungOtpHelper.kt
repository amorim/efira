package com.efira.app.modem.shizuku

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.efira.app.modem.sec.SamsungOtp
import java.io.ByteArrayOutputStream
import kotlin.system.exitProcess

/**
 * Shell helper run through app_process for the one-time Silent log authorisation: starts Samsung's service menu on an
 * off-screen display, opens its Silent log menu, reads the key it shows (old and new dialogs), enters the code the
 * service mode app computes, and lets the menu write its authorisation. The screen must be on and unlocked: the menu is
 * an activity and the system does not resume activities behind a keyguard. The assistant setting is put back as soon
 * as the menu is on the display, and also when the flow fails or times out.
 */
@SuppressLint("NewApi", "PrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi")
internal object SamsungOtpHelper {
    private const val DISPLAY_FLAGS = 1 or 8 or 64 or (1 shl 8)
    private const val SYS_DUMP = "com.sec.android.app.servicemodeapp/.SysDump"
    private const val TASK_MS = 7_000L
    private const val CLICK_MS = 10_000L
    private const val KEY_MS = 8_000L
    private const val DIALOG_MS = 3_000L
    private const val OUTCOME_MS = 8_000L
    private const val FILE_MS = 2_000L

    /** A refusal is on the screen well before this. */
    private const val TAKEN_MS = 2_500L
    private val KEY = Regex("""Key\s*[:：]\s*([0-9A-Za-z]{5,10})""")
    private val KEY_PLAIN = Regex("""^\s*(01\d{6})\s*$""")
    private val SILENT_LOG_OFF = Regex("""(?:Silent|Modem)\s+Log\s*[:：]\s*Off""", RegexOption.IGNORE_CASE)
    private val TASK_HEAD = Regex("""(?:RootTask|Task)\{[^}]*#(\d+)""")
    private val ACT_TASK = Regex("""\bt(\d+)[}\s]""")
    private const val CLICKABLE_DEPTH = 10
    private const val TRACE_LINES = 8

    @JvmStatic
    fun main(args: Array<String>) {
        var result = "error|failed|no result"
        try {
            runCatching { Hidden.lift() }
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            result = run()
        } catch (failure: Throwable) {
            val cause = (failure as? java.lang.reflect.InvocationTargetException)?.targetException ?: failure
            // Before the result line, for the journal: where it broke.
            cause.stackTrace.take(TRACE_LINES).forEach { println("  at $it") }
            result = "error|failed|" + clean(cause.message ?: cause.javaClass.simpleName)
        }
        println(result)
        System.out.flush()
        exitProcess(0)
    }

    private fun run(): String {
        val shell = shellContext()
        val power = shell.getSystemService(PowerManager::class.java)
        if (power?.isInteractive != true || locked()) return "error|locked|screen is off or locked"
        var oldAssistant: String? = null
        var restored = false
        var shown: DisplayBox? = null
        var ui: Ui? = null
        var task = 0
        try {
            val old = sh("settings get secure assistant").trim()
            oldAssistant = old
            sh("settings put secure assistant $SYS_DUMP")
            val box = createDisplay(shell)
            shown = box
            val displayId = box.display.display.displayId
            startMenu(shell)
            task = waitTask(SystemClock.elapsedRealtime() + TASK_MS)
            if (task <= 0) return "error|no_task|the service menu did not start"
            SystemClock.sleep(400)
            if (!moveTask(task, displayId)) return "error|move|the service menu did not move"
            restoreAssistant(old)
            restored = true
            SystemClock.sleep(500)
            val screen = Ui(displayId).also { it.connect() }
            ui = screen
            if (!screen.clickMatching(SILENT_LOG_OFF, SystemClock.elapsedRealtime() + CLICK_MS)) {
                return "error|menu|Silent log button not found"
            }
            val key = screen.waitKey(SystemClock.elapsedRealtime() + KEY_MS) ?: return "error|no_key|the one-time key did not appear"
            val otp = SamsungOtp.code(key, System.currentTimeMillis()) ?: return "error|otp|the key was not understood"
            val dialog = screen.waitDialog(SystemClock.elapsedRealtime() + DIALOG_MS)
                ?: return "error|dialog|the code field did not appear"
            if (!dialog.enterEdit(otp)) return "error|input|the code could not be entered"
            SystemClock.sleep(200)
            if (!dialog.clickOk() && !screen.clickExactText("Verify", SystemClock.elapsedRealtime() + 1_500L) &&
                !screen.clickExactText("OK", SystemClock.elapsedRealtime() + 1_500L)
            ) {
                return "error|dialog|the confirm button did not take the code"
            }
            val outcome = screen.waitOutcome(SystemClock.elapsedRealtime() + OUTCOME_MS)
                ?: return "error|result|the menu gave no answer"
            if (!outcome.enabled) return "error|refused|the one-time code was not accepted"
            outcome.clickOk()
            if (!waitFile(FILE_MS) && !fileHidden()) return "error|file|the authorisation was not written"
            return "ok|$key"
        } finally {
            runCatching { ui?.close() }
            runCatching { shown?.release() }
            if (!restored && oldAssistant != null) restoreAssistant(oldAssistant)
            val ended = if (task > 0) task else runCatching { findTask() }.getOrNull() ?: 0
            if (ended > 0) runCatching { removeTask(ended) }
        }
    }

    /**
     * Asked of the window service itself: on Android 17 a KeyguardManager can't be made in a process that is no app's
     * («ApplicationSharedMemory not initialized»). The app has looked too, right before.
     */
    private fun locked(): Boolean = runCatching {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window")
        val windows = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        Class.forName("android.view.IWindowManager").getMethod("isKeyguardLocked").invoke(windows) as Boolean
    }.getOrDefault(false)

    private fun shellContext(): Context {
        val threadClass = Class.forName("android.app.ActivityThread")
        val current = threadClass.getMethod("currentActivityThread").invoke(null)
            ?: threadClass.getMethod("systemMain").invoke(null)
        val system = threadClass.getMethod("getSystemContext").invoke(current) as Context
        return system.createPackageContext("com.android.shell", 0)
    }

    private class DisplayBox(val display: VirtualDisplay, val texture: SurfaceTexture, val surface: Surface) {
        fun release() {
            display.release()
            surface.release()
            texture.release()
        }
    }

    @Suppress("DEPRECATION")
    private fun createDisplay(shell: Context): DisplayBox {
        val dm = shell.getSystemService(DisplayManager::class.java) ?: error("no display manager")
        val metrics = DisplayMetrics()
        dm.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(metrics) ?: error("no display")
        val width = minOf(metrics.widthPixels, metrics.heightPixels)
        val height = maxOf(metrics.widthPixels, metrics.heightPixels)
        val texture = SurfaceTexture(false).apply { setDefaultBufferSize(width, height) }
        val surface = Surface(texture)
        val display = dm.createVirtualDisplay("efira-samsung-otp", width, height, metrics.densityDpi, surface, DISPLAY_FLAGS)
            ?: error("no virtual display")
        return DisplayBox(display, texture, surface)
    }

    private fun restoreAssistant(old: String) {
        val value = old.trim()
        if (value.isEmpty() || value == "null") runCatching { sh("settings delete secure assistant") }
        else runCatching { sh("settings put secure assistant " + quote(value)) }
    }

    private fun startMenu(shell: Context) {
        val launched = runCatching {
            val search = shell.getSystemService(Context.SEARCH_SERVICE)
            val method = Class.forName("android.app.SearchManager").getMethod("launchAssist", Bundle::class.java)
            method.invoke(search, Bundle())
        }.isSuccess
        if (!launched) runCatching { sh("input keyevent KEYCODE_ASSIST") }
    }

    private fun moveTask(task: Int, displayId: Int): Boolean = runCatching {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        val iface = Class.forName("android.app.IActivityTaskManager")
        val args = arrayOf<Any>(task, displayId)
        // Android 12 renamed the call; before that the same transaction is moveStackToDisplay.
        runCatching {
            iface.getMethod("moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(atm, *args)
            true
        }.getOrElse {
            iface.getMethod("moveStackToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(atm, *args)
            true
        }
    }.getOrDefault(false)

    private fun removeTask(task: Int) {
        runCatching {
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            val method = Class.forName("android.app.IActivityTaskManager")
                .getMethod("removeTask", Int::class.javaPrimitiveType)
            method.invoke(atm, task)
        }
    }

    private fun waitTask(until: Long): Int {
        while (SystemClock.elapsedRealtime() < until) {
            findTask()?.let { return it }
            SystemClock.sleep(120)
        }
        return 0
    }

    private fun findTask(): Int? {
        val dump = sh("dumpsys activity activities 2>/dev/null")
        var current: Int? = null
        for (line in dump.lineSequence()) {
            TASK_HEAD.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { current = it }
            if (!line.contains("SysDump")) continue
            ACT_TASK.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            current?.let { return it }
        }
        return null
    }

    private fun fileThere(): Boolean = sh("[ -f /efs/sec_efs/.otp_auth ] && echo yes || echo no").trim() == "yes"

    /** The shell user may not look into the folder on every build: the menu's own word counts then. */
    private fun fileHidden(): Boolean = "denied" in sh("ls /efs/sec_efs/.otp_auth")

    private fun waitFile(timeoutMs: Long): Boolean {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (fileThere()) return true
            if (SystemClock.elapsedRealtime() >= until) return false
            SystemClock.sleep(100)
        }
    }

    private fun clean(text: String): String = text.replace('|', '/').replace('\n', ' ').trim().take(200)

    private class Node(
        val node: AccessibilityNodeInfo,
        val text: String,
        val desc: String,
        val cls: String,
        val bounds: Rect,
    ) {
        fun click(): Boolean {
            var current: AccessibilityNodeInfo? = node
            var depth = 0
            while (current != null && depth++ < CLICKABLE_DEPTH) {
                if (current.isClickable) {
                    if (runCatching { current.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) return true
                }
                current = runCatching { current.parent }.getOrNull()
            }
            return false
        }
    }

    private class Ui(private val displayId: Int) {
        private val thread = HandlerThread("efira-samsung-otp-rows").apply { start() }
        private val automation: UiAutomation

        init {
            val connection = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance()
            val constructor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, Class.forName("android.app.IUiAutomationConnection"))
            constructor.isAccessible = true
            automation = constructor.newInstance(thread.looper, connection)
        }

        fun connect() {
            UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
                .invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            val info = automation.serviceInfo
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = info
        }

        fun close() {
            runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(automation) }
            thread.quitSafely()
        }

        private fun windows(): List<AccessibilityWindowInfo> {
            val all = runCatching { automation.windowsOnAllDisplays }.getOrNull() ?: return emptyList()
            return all.get(displayId).orEmpty()
        }

        private fun nodes(window: AccessibilityWindowInfo): List<Node> = ArrayList<Node>().also { list ->
            runCatching { window.root }.getOrNull()?.let { collect(it, 0, list) }
        }

        private fun nodes(): List<Node> = windows().flatMap { nodes(it) }

        private fun collect(node: AccessibilityNodeInfo, depth: Int, out: MutableList<Node>) {
            if (depth >= 40) return
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val cls = node.className?.toString().orEmpty()
            if (text.isNotEmpty() || desc.isNotEmpty() || cls == "android.widget.EditText") {
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                out += Node(node, text, desc, cls, bounds)
            }
            for (i in 0 until node.childCount) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                collect(child, depth + 1, out)
            }
        }

        private fun click(node: Node): Boolean {
            if (node.click()) return true
            val bounds = node.bounds
            if (bounds.isEmpty) return false
            sh("input -d $displayId tap ${bounds.centerX()} ${bounds.centerY()}")
            return true
        }

        fun clickMatching(pattern: Regex, until: Long): Boolean {
            while (SystemClock.elapsedRealtime() < until) {
                val found = nodes().firstOrNull { pattern.matches(it.text.trim()) }
                if (found != null && click(found)) return true
                SystemClock.sleep(150)
            }
            return false
        }

        fun clickExactText(text: String, until: Long): Boolean {
            while (SystemClock.elapsedRealtime() < until) {
                val found = nodes().firstOrNull { it.text.trim().equals(text, ignoreCase = true) }
                if (found != null && click(found)) return true
                SystemClock.sleep(100)
            }
            return false
        }

        fun waitKey(until: Long): String? {
            while (SystemClock.elapsedRealtime() < until) {
                for (node in nodes()) {
                    for (value in arrayOf(node.text, node.desc)) {
                        val found = KEY.find(value)?.groupValues?.get(1)
                            ?: KEY_PLAIN.find(value)?.groupValues?.get(1)
                        if (found != null) return found
                    }
                }
                SystemClock.sleep(150)
            }
            return null
        }

        fun waitDialog(until: Long): Dialog? {
            while (SystemClock.elapsedRealtime() < until) {
                for (window in windows()) {
                    val list = nodes(window)
                    val edit = list.firstOrNull { it.cls == "android.widget.EditText" } ?: continue
                    return Dialog(list, edit)
                }
                SystemClock.sleep(120)
            }
            return null
        }

        fun waitOutcome(until: Long): Outcome? {
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() < until) {
                var input = false
                for (window in windows()) {
                    val list = nodes(window)
                    val enabled = list.firstOrNull { it.text.contains("OTP Authentication enabled", ignoreCase = true) }
                    val failed = list.firstOrNull { it.text.contains("OTP Authentication Failed", ignoreCase = true) }
                    if (enabled != null) return Outcome(list, enabled = true)
                    if (failed != null) return Outcome(list, enabled = false)
                    if (list.any { it.cls == "android.widget.EditText" }) input = true
                }
                // Android 17's menu says only a refusal; a code it takes closes the dialog and goes on to the filters.
                val gone = if (input) 0L else SystemClock.elapsedRealtime() - start
                if (gone >= 1_000L && fileThere() || gone >= TAKEN_MS && fileHidden()) return Outcome(emptyList(), enabled = true)
                SystemClock.sleep(120)
            }
            return null
        }
    }

    private class Dialog(private val nodes: List<Node>, private val edit: Node) {
        fun enterEdit(code: String): Boolean {
            runCatching { edit.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, code) }
            return runCatching { edit.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        }

        fun clickOk(): Boolean = nodes.firstOrNull {
            val text = it.text.trim()
            text.equals("Verify", ignoreCase = true) || text.equals("OK", ignoreCase = true)
        }?.click() == true
    }

    private class Outcome(private val nodes: List<Node>, val enabled: Boolean) {
        fun clickOk() {
            nodes.firstOrNull { it.text.trim().equals("OK", ignoreCase = true) }?.click()
        }
    }
}

private fun sh(command: String): String = try {
    val process = ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start()
    val out = ByteArrayOutputStream()
    process.inputStream.use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
        }
    }
    process.waitFor()
    out.toString(Charsets.UTF_8.name())
} catch (_: Exception) {
    ""
}

private fun quote(text: String): String = "'" + text.replace("'", "'\\''") + "'"
