package com.efira.app.modem.pixel

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Reading
import com.efira.app.modem.log.DiagRecord
import com.efira.app.modem.log.TickTimes
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.ShellLogs
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.sec.SdmRaw
import com.efira.app.modem.sec.ShannonSource
import com.efira.app.modem.shizuku.SamsungSilentLog.State
import com.efira.app.modem.shizuku.ShellSession
import com.efira.app.modem.shizuku.ShizukuShell
import com.efira.app.modem.shizuku.SilentLogSource
import com.efira.app.modem.shizuku.asShellWord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** What the firmware of a Pixel with an Exynos modem (6 to 10) offers the shell user of the modem's log. */
object PixelLog {
    private const val INIT = "/vendor/etc/init"

    /** The modem's logger with its switch in Developer options: apps may read init's rules. */
    fun available(): Boolean = Build.MANUFACTURER.equals("Google", ignoreCase = true) && ShannonSource.likely() && rules().any { "modem_logging_control" in it.name }

    /** init has the modem flush its events when bugreportd starts: Pixel 6–10 firmware of 2025 and later, not older. */
    internal fun events(): Boolean = rules().any { file ->
        "shared_modem_platform" in file.name && runCatching { "init.svc.bugreportd=running" in file.readText() }.getOrDefault(false)
    }

    private fun rules(): List<File> = runCatching { File(INIT).listFiles()?.toList() }.getOrNull().orEmpty()
}

/**
 * A Pixel's modem log without root: signalling out of bug reports ([PixelLogHelper]), 12–25 s old as it is shown, and the few
 * events the modem hands over at once. The figures stay Android's: of the physical layer a report holds only the seconds
 * after the logger's start.
 */
internal class PixelLogSource(private val context: Context, private val scope: CoroutineScope) : SilentLogSource {
    override var onLogs: ((List<QcLogRaw>) -> Unit)? = null
    override var onDiag: ((DiagRecord) -> Unit)? = null

    private val log = MutableStateFlow<State>(State.Off)
    override val logState: StateFlow<State> = log.asStateFlow()

    /** The readings are never the log's. */
    override val readsLog: Boolean get() = false

    /** A file of the log has been read since it was switched on. */
    @Volatile
    var reads = false
        private set

    /** The signalling is looked at: one report after another then. */
    @Volatile
    var watched = false
        set(value) {
            if (field == value) return
            field = value
            pace()
        }

    /** Another page lies over the one [watched]. */
    @Volatile
    var covered = false
        set(value) {
            if (field == value) return
            field = value
            pace()
        }

    private val numbers = AtomicLong()
    private val lately = ArrayDeque<String>()

    /** The modem told of a connection's moment since the last pass: signalling is under way. */
    @Volatile
    private var busy = true

    private var job: Job? = null
    private var leaving: Job? = null
    private var wanted = false
    private var session: ShellSession? = null
    private var paced = ""

    /** Messages of the first file from before this are left out: the logger may have been on for hours. */
    private var since = 0L

    override fun overShell(base: Flow<Reading>, allowed: () -> Boolean, wanted: () -> Boolean): Flow<Reading> =
        base.onEach { turn(wanted(), allowed()) }.onCompletion { leave() }

    @Synchronized
    private fun turn(on: Boolean, shell: Boolean) {
        leaving?.cancel()
        leaving = null
        if (!on || !shell) {
            stop()
            told(if (on) State.NoShizuku else State.Off)
            return
        }
        wanted = true
        if (job?.isActive == true) {
            pace()
            return
        }
        since = System.currentTimeMillis() - LOOK_BACK_MS
        val before = job
        told(State.Starting)
        job = scope.launch(Dispatchers.IO) {
            before?.join()
            follow()
        }
    }

    /** The readings have ended; they may begin again soon. */
    @Synchronized
    private fun leave() {
        if (job?.isActive != true) return
        leaving?.cancel()
        leaving = scope.launch {
            delay(LEAVE_MS)
            stop()
            told(State.Off)
        }
    }

    @Synchronized
    private fun stop() {
        wanted = false
        reads = false
        end(session ?: return)
        session = null
    }

    /** The helper leaves when its input closes, and the shell around it tidies up; it is waited for, not killed. */
    private fun end(session: ShellSession) {
        runCatching { session.input.close() }
        thread(name = "efira-pixel-log-end", isDaemon = true) {
            val until = SystemClock.elapsedRealtime() + END_MOST_MS
            while (session.alive && SystemClock.elapsedRealtime() < until) Thread.sleep(200)
            session.stop()
        }
    }

    override fun startLogAgain() {
        thread(name = "efira-pixel-log-ask", isDaemon = true) { say("now") }
    }

    override fun shutdown() = stop()

    private fun told(state: State) {
        if (log.value == state) return
        log.value = state
        ModemJournal.add("The phone's logger: ${state.word}")
    }

    private suspend fun follow() {
        while (wanted) {
            val why = try {
                open().let { read(it) }
                "the helper has left"
            } catch (failure: Exception) {
                failure.message ?: failure.javaClass.simpleName
            } finally {
                synchronized(this) { session?.let(::end); session = null }
            }
            if (!wanted) return
            told(State.Failed(why))
            delay(AGAIN_MS)
        }
    }

    private fun open(): ShellSession {
        val own = "efira-pixel.${context.packageName}"
        val command = listOf(
            "CLASSPATH=${context.applicationInfo.sourceDir.asShellWord()} app_process /system/bin", PixelLogHelper::class.java.name, own,
            if (PixelLog.events()) "events" else "",
        ).joinToString(" ")
        val started = ShizukuShell.open(arrayOf("/system/bin/sh", "-c", around(own, command)))
        synchronized(this) {
            if (!wanted) {
                end(started)
                throw IOException("no longer wanted")
            }
            session = started
            paced = ""
        }
        pace()
        return started
    }

    private fun pace() {
        val front = inFront()
        // With the logger off a pass only shows that it still is.
        val every = when {
            log.value == State.ByHand -> if (front) SWITCH_LOOK_MS else SLOW_MS
            front && watched && !covered -> 0L
            // Other pages show what RRC and NAS told too: carriers, bearers, the cells' configuration.
            front -> FRONT_MS
            // Without its events nothing tells a quiet modem from a busy one.
            busy || !PixelLog.events() -> SLOW_MS
            else -> QUIET_MS
        }
        val line = "pace $every ${if (front) FLUSH_MS else FLUSH_AWAY_MS}"
        thread(name = "efira-pixel-log-pace", isDaemon = true) { say(line, once = true) }
    }

    /** [once]: not said again while it is the last said. */
    private fun say(line: String, once: Boolean = false) = synchronized(numbers) {
        val now = synchronized(this) { session } ?: return
        if (once && line == paced) return
        val said = runCatching {
            now.input.write("$line\n".toByteArray())
            now.input.flush()
        }.isSuccess
        if (once && said) paced = line
    }

    private fun inFront(): Boolean =
        ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND

    // ── What the helper sends ──

    private fun read(session: ShellSession) {
        val input = DataInputStream(session.output.buffered(1 shl 16))
        begin(input)
        while (true) {
            val type = input.read()
            if (type < 0) return
            val size = input.readInt()
            if (size < 0 || size > MOST_BYTES) throw IOException("the helper announced $size bytes")
            when (type) {
                PixelLogHelper.FILE -> file(input, size)
                PixelLogHelper.EVENT -> event(String(ByteArray(size).also(input::readFully)))
                PixelLogHelper.PASS -> passed(JSONObject(String(ByteArray(size).also(input::readFully))))
                else -> throw IOException("the helper sent something unknown")
            }
        }
    }

    /** Whatever the runtime says before the helper does is passed over. */
    private fun begin(input: DataInputStream) {
        val said = StringBuilder()
        while (!said.endsWith(PixelLogHelper.MAGIC)) {
            val byte = input.read()
            if (byte < 0 || said.length > 4_000) throw IOException(said.toString().trim().ifEmpty { "the helper did not start" }.takeLast(200))
            said.append(byte.toChar())
        }
    }

    private fun file(input: DataInputStream, size: Int) {
        val name = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) throw EOFException()
            if (byte == 0) break
            name.append(byte.toChar())
        }
        val file = File(context.cacheDir, "pixel-log.sdm")
        try {
            file.outputStream().use { out ->
                val bytes = ByteArray(1 shl 16)
                var left = size - name.length - 1
                while (left > 0) {
                    val read = input.read(bytes, 0, minOf(left, bytes.size))
                    if (read < 0) throw EOFException()
                    out.write(bytes, 0, read)
                    left -= read
                }
            }
            val found = SbuffMessages.read(File(context.applicationInfo.nativeLibraryDir, "libefira-sdmread.so"), file, numbers::incrementAndGet)
            val fresh = found.filter { it.at >= since }
            val newest = fresh.maxOfOrNull { it.at }
            note("$name: ${file.length()} B, ${found.size} messages" + (newest?.let { ", the newest ${(System.currentTimeMillis() - it) / 100 / 10.0} s old" } ?: "") + (if (fresh.size < found.size) ", ${found.size - fresh.size} too old" else ""))
            reads = true
            told(State.Reading)
            if (fresh.any { it.code != SdmRaw.CLOCK }) onLogs?.invoke(fresh)
        } finally {
            file.delete()
        }
    }

    private fun passed(said: JSONObject) {
        note(said.toString())
        if (said.has("ms")) busy = false
        when {
            said.has("error") -> told(State.Failed(said.optString("error")))
            said.has("logging") && !said.optBoolean("logging") -> told(State.ByHand)
            said.has("events") -> ModemJournal.add("The modem's events: ${said.optString("events")}")
        }
        pace()
    }

    private fun event(line: String) {
        val event = PixelEvents.parse(line) ?: return
        val named = PixelEvents.told(event)
        note("event %08x %s%s".format(event.token, event.text, named?.let { " = ${it.title}" }.orEmpty()), event.at)
        if (event.token in PixelEvents.MOMENTS && !busy) {
            busy = true
            pace()
        }
        // The first ones were kept from before.
        if (named != null && event.at >= since) onLogs?.invoke(listOf(ShellLogs.event(numbers.incrementAndGet(), event.at, named.slot + 1, named.title, named.detail, modem = true)))
    }

    private fun note(line: String, at: Long = System.currentTimeMillis()) = synchronized(lately) {
        if (lately.size >= NOTES) lately.removeFirst()
        lately += SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(at)) + " " + line
    }

    /** For the debug archive: how the passes went and what the modem's events were. */
    fun report(): String = buildString {
        appendLine("State: ${log.value.word}")
        appendLine("Modem: ${Build.getRadioVersion()}; events by init's rule: ${PixelLog.events()}")
        appendLine(runCatching { ShizukuShell.exec(REPORT, 15_000) }.getOrElse { "error: $it" })
        appendLine()
        synchronized(lately) { lately.forEach(::appendLine) }
    }

    internal companion object {
        /** Between two reports while the app is in front on another page; a pass writes ~20 MB and costs 3.3 s of processor. */
        const val FRONT_MS = 30_000L

        /** … while nobody looks and signalling goes on. */
        const val SLOW_MS = 120_000L

        /** … and while the modem tells of no connection: its own store of messages holds about 25 minutes. */
        const val QUIET_MS = 600_000L
        const val SWITCH_LOOK_MS = 20_000L

        /** A flush costs 0.12 s of processor time; the modem keeps some 45 s of events by itself. */
        const val FLUSH_MS = 1_000L
        const val FLUSH_AWAY_MS = 5_000L
        const val LOOK_BACK_MS = 600_000L
        private const val LEAVE_MS = 5_000L
        private const val AGAIN_MS = 30_000L
        private const val END_MOST_MS = 5_000L
        private const val MOST_BYTES = 256 shl 20
        private const val NOTES = 600

        private const val REPORT = "getprop | grep -E 'init.svc.(bugreportd|dumpstatez|vendor.dumpstate)|log.tag.shamp'; ls -la /bugreports/ | tail -n 20; cmd appops get com.android.shell VIBRATE; ls -la /data/local/tmp | grep efira-pixel; ls -la /vendor/etc/init | grep -iE 'modem|dumpstate'"

        /**
         * [command] with what has to be undone after it, however it ended. SIGTERM, which Shizuku ends its processes with, waits
         * here for its end; ignored, it would be by all the programs the helper starts too.
         */
        fun around(own: String, command: String): String {
            val mark = PixelLogHelper.fastMark(own)
            val level = PixelLogHelper.LOG_LEVEL
            return """
                trap : TERM HUP
                level=$(getprop $level)
                $command
                if [ "$(getprop $level)" = D ] && [ "${'$'}level" != D ]; then setprop $level "${'$'}level"; fi
                if [ -e $mark ]; then
                    cmd power set-fixed-performance-mode-enabled false >/dev/null 2>&1
                    rm -f $mark
                fi
                ps -A -o PID,ARGS | while read -r pid program; do
                    case "${'$'}program" in '${PixelLogHelper.HUSH} '*|'${PixelLogHelper.EVENT_LINES} -T '*' -s ${PixelEvents.TAG}:D') kill -9 ${'$'}pid ;; esac
                done
                rm -f ${PixelLogHelper.DIR}/$own.[01].*
            """.trimIndent()
        }
    }
}

/** The messages of a log file through the app's own reader of such files (modemd/build-readers.sh), at the modem's times. */
internal object SbuffMessages {
    /** One round of figures at the most: only the messages are wanted. */
    private const val RATE_MS = 3_600_000L
    private const val PATIENCE_S = 60L

    fun read(reader: File, file: File, number: () -> Long): List<QcLogRaw> {
        val process = ProcessBuilder(reader.path, "--rate", RATE_MS.toString(), "sdm:${file.path}").redirectError(File("/dev/null")).start()
        try {
            process.outputStream.close()
            val out = process.inputStream.bufferedReader().useLines { of(it, number) }
            if (!process.waitFor(PATIENCE_S, TimeUnit.SECONDS)) throw IOException("the log file was not read in time")
            if (process.exitValue() != 0) throw IOException("the log file could not be read (${process.exitValue()})")
            return out
        } finally {
            process.destroy()
        }
    }

    /**
     * The logger stamps all the modem had kept with the moment it was handed over: each message gets the time of its tick, by the
     * reader's reading of the modem's clock, which goes before them. In order of time; none without a clock.
     */
    fun of(lines: Sequence<String>, number: () -> Long): List<QcLogRaw> {
        class Raw(val sim: Int, val code: Int, val tick: Long, val payload: ByteArray)

        val raws = ArrayList<Raw>()
        var clock: Pair<Long, Long>? = null
        for (line in lines) {
            if (!line.startsWith("L ")) continue
            val reply = JSONObject(line.substring(2))
            reply.optJSONObject("clock")?.let { clock = it.optLong("t") to it.optLong("k") }
            val list = reply.optJSONArray("msgs") ?: continue
            for (index in 0 until list.length()) {
                val item = list.optJSONObject(index) ?: continue
                val payload = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
                raws += Raw(item.optInt("r", 1), SdmRaw.signalCode(item.optInt("g"), item.optInt("c")), item.optLong("k"), payload)
            }
        }
        val (at, tick) = clock?.takeIf { it.first > 0 } ?: return emptyList()
        val placed = raws.map { it to at - Math.round((tick - it.tick).toInt() * 1000.0 / TickTimes.TICKS_A_SECOND) }.sortedBy { it.second }
        return listOf(SdmRaw.clock(at, tick)) + placed.map { (raw, time) -> QcLogRaw(number(), time, raw.sim, raw.code, raw.payload, raw.tick) }
    }
}
