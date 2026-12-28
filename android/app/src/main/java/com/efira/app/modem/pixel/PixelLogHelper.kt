package com.efira.app.modem.pixel

import android.annotation.SuppressLint
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.system.Os
import com.efira.app.modem.shizuku.Hidden
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.system.exitProcess

/**
 * Run by app_process as the shell user: takes the log of a Pixel's Exynos modem out of telephony bug reports, one after
 * another, and has the modem hand over its events in between.
 *
 * The modem's log files are closed to the shell; a report has the vendor's dumpstate service pack the newest five of them.
 * The report itself is cancelled as soon as that service is at work: it finishes its tar by itself, in files that are renamed
 * before, so neither the cancelled report nor the next one touches them. The service stops the modem's logger for it (a plain
 * wait of 7 s) and starts it again: each pass ends a file of its own, and the modem keeps its messages meanwhile.
 *
 * Events: init has the modem flush them whenever the service bugreportd starts, and the shell may start it; waiting for a
 * report it does nothing else, and is stopped at once. They are read out of the main log, where shared_modem_platform writes
 * them in words once `log.tag.shamp` lets its debug lines through: it sets its own floor to info otherwise.
 *
 * On stdin a line each: `pace <ms between two passes> <ms between two flushes>`, `now`; it leaves when stdin closes. On stdout
 * [MAGIC], then frames: a type, the length (u32, big-endian), the bytes.
 */
@SuppressLint("PrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi", "NewApi")
internal object PixelLogHelper {
    const val MAGIC = "EFIRA-PIXEL-1\n"

    /** A log file: its name, a zero, its bytes. */
    const val FILE = 'F'.code

    /** A line of the modem's events ([PixelEvents.parse]). */
    const val EVENT = 'E'.code

    /** How a pass went, JSON. */
    const val PASS = 'P'.code

    const val DIR = "/bugreports"

    fun fastMark(own: String) = "/data/local/tmp/$own.fast"

    const val HUSH = "cmd vibrator_manager synced -f -d efira-report"

    /** Lets shared_modem_platform's debug lines, the events, into the log; given back as it was when the helper leaves. */
    const val LOG_LEVEL = "log.tag.${PixelEvents.TAG}"
    private const val SHELL_UID = 2000

    /** [args]: what this app's files are named by, and "events" where the modem's are to be had. */
    @JvmStatic
    fun main(args: Array<String>) {
        val out = Frames(FileOutputStream(FileDescriptor.out))
        try {
            runCatching { Hidden.lift() }
            val events = args.getOrNull(1) == "events"
            // Other apps' log lines are read only with the group log, which setuid takes from a process that was root.
            val reader = if (events) runCatching { eventLines(System.currentTimeMillis()) }.getOrNull() else null
            // Shizuku may run as root; the report is asked for as the shell's.
            if (Os.getuid() == 0) {
                Os.setgid(SHELL_UID)
                Os.setuid(SHELL_UID)
            }
            Worker(out, args[0], events, reader).run()
        } catch (failure: Throwable) {
            runCatching { out.json(JSONObject().put("error", failure.toString())) }
        }
        exitProcess(0)
    }

    private class Frames(stream: FileOutputStream) {
        private val out = DataOutputStream(stream.buffered(1 shl 16))

        @Synchronized
        fun begin() {
            out.write(MAGIC.toByteArray())
            out.flush()
        }

        @Synchronized
        fun send(type: Int, bytes: ByteArray, count: Int = bytes.size) {
            out.write(type)
            out.writeInt(count)
            out.write(bytes, 0, count)
            out.flush()
        }

        fun json(said: JSONObject) = send(PASS, said.toString().toByteArray())

        @Synchronized
        fun file(tar: RandomAccessFile, entry: SbuffArchive.Entry) {
            val name = entry.name.toByteArray() + 0
            out.write(FILE)
            out.writeInt(name.size + entry.size.toInt())
            out.write(name)
            tar.seek(entry.offset)
            val bytes = ByteArray(1 shl 16)
            var left = entry.size
            while (left > 0) {
                val read = tar.read(bytes, 0, minOf(left, bytes.size.toLong()).toInt())
                if (read < 0) throw IOException("the archive ended early")
                out.write(bytes, 0, read)
                left -= read
            }
            out.flush()
        }
    }

    /** The modem's events in the main log from [since] on; see [PixelEvents]. */
    private fun eventLines(since: Long): Process =
        ProcessBuilder(EVENT_LINES.split(' ') + listOf("-T", "%d.%03d".format(Locale.ROOT, since / 1000, since % 1000), "-s", "${PixelEvents.TAG}:D"))
            .redirectError(File("/dev/null")).start()

    private class Worker(private val out: Frames, private val own: String, private val events: Boolean, @Volatile private var logcat: Process?) {
        /** The vendor side's two files of a report, under names of ours. */
        private inner class Report(number: Int) {
            val text = File(DIR, "$own.$number.txt")
            val pack = File(DIR, "$own.$number.bin")

            fun delete() {
                text.delete()
                pack.delete()
            }
        }

        private var reports = 0

        /** The report after the one at work, waiting for it at the vendor side, which takes them in turn. */
        private var ahead: FutureTask<Report>? = null

        /** There while the processor is held at a steady high speed: the shell around this process undoes that by it. */
        private val fastMark = File(fastMark(own))

        /** Held while a report of ours is being started: a flush would stop the service under it. */
        private val service = ReentrantLock()

        private val waiting = Object()
        @Volatile private var quit = false
        @Volatile private var every = Long.MAX_VALUE
        @Volatile private var flushEvery = 1_000L
        private var passedAt = 0L
        private var asked = false

        /** The log level as it was, when this process changed it. */
        private var levelBefore: String? = null

        /** Files of earlier passes. */
        private val seen = HashSet<String>()

        fun run() {
            out.begin()
            thread(isDaemon = true) { orders() }
            if (events) {
                thread(isDaemon = true) { events() }
                thread(isDaemon = true) { flushes() }
            }
            try {
                while (awaitTurn()) {
                    val said = try {
                        pass()
                    } catch (failure: Exception) {
                        val cause = (failure as? InvocationTargetException)?.targetException ?: failure
                        JSONObject().put("error", cause.message ?: cause.javaClass.simpleName)
                    }
                    out.json(said)
                    if (said.has("error")) pause(AFTER_ERROR_MS)
                }
            } finally {
                logcat?.destroyForcibly()
                levelBefore?.let { before -> runCatching { if (property(LOG_LEVEL) == LEVEL) set.invoke(null, LOG_LEVEL, before) } }
                fast(false)
                runCatching { ahead?.get(LEAVE_MS, TimeUnit.MILLISECONDS)?.delete() }
                // A flush cut off between its start and its stop would leave bugreportd waiting, which holds every report back.
                runCatching { service.tryLock(LEAVE_MS, TimeUnit.MILLISECONDS) }
            }
        }

        private fun orders() {
            try {
                for (line in System.`in`.bufferedReader().lineSequence()) {
                    val words = line.trim().split(' ')
                    synchronized(waiting) {
                        when (words[0]) {
                            "pace" -> {
                                every = words.getOrNull(1)?.toLongOrNull() ?: every
                                flushEvery = words.getOrNull(2)?.toLongOrNull()?.coerceAtLeast(500) ?: flushEvery
                            }
                            "now" -> asked = true
                        }
                        waiting.notifyAll()
                    }
                }
            } catch (_: IOException) {
                // Closed under the read: the same as its end.
            }
            quit = true
            synchronized(waiting) { waiting.notifyAll() }
        }

        /** Waits for the next pass; false when it is time to leave. */
        private fun awaitTurn(): Boolean = synchronized(waiting) {
            while (!quit) {
                val due = if (asked || ahead != null || passedAt == 0L && every != Long.MAX_VALUE) 0 else if (every == Long.MAX_VALUE) Long.MAX_VALUE else passedAt + every
                val left = due - SystemClock.elapsedRealtime()
                if (left <= 0) {
                    asked = false
                    passedAt = SystemClock.elapsedRealtime()
                    return true
                }
                waiting.wait(minOf(left, 60_000))
            }
            false
        }

        private fun pause(ms: Long) = synchronized(waiting) { if (!quit) waiting.wait(ms) }

        // ── A pass ──

        /** The next report, begun already or begun here. */
        private fun next(): Report {
            val waiting = ahead ?: return begin(alone = true)
            ahead = null
            return try {
                waiting.get()
            } catch (failure: ExecutionException) {
                throw failure.cause ?: failure
            }
        }

        private fun pass(): JSONObject {
            val report = next()
            val began = SystemClock.elapsedRealtime()
            val follow = Sections()
            var length = 0L
            var still = 0L
            var hurried = false
            var logs: List<SbuffArchive.Entry>? = null
            try {
                RandomAccessFile(report.pack, "r").use { tar ->
                    while (logs == null) {
                        if (quit) return JSONObject().put("left", true)
                        val now = SystemClock.elapsedRealtime()
                        if (now - began > (if (report.text.length() == 0L) UNHEARD_MS else PASS_MOST_MS)) throw IOException("the vendor side did not make its archive")
                        follow.read(report.text)
                        if (!hurried && every == 0L && follow.loggerMs != null) {
                            hurried = true
                            // The rest is work, not waiting: the thermal part alone is hundreds of small programs, three times
                            // slower without; held for it alone, the pass is 0.85 s longer.
                            fast(true)
                            // A report takes 1.2 s to get to the vendor side: less than what is left here.
                            ahead = FutureTask { begin(alone = false) }.also { thread(isDaemon = true) { it.run() } }
                        }
                        val grown = tar.length()
                        if (grown != length) {
                            if (length == 0L) fast(false)
                            length = grown
                            still = now
                        } else if (length > 0 && now - still >= STILL_MS) {
                            logs = SbuffArchive.logs(tar)
                        }
                        Thread.sleep(LOOK_MS)
                    }
                    val all = logs.orEmpty()
                    // The files from before the first pass were not asked for, but for the one just ended.
                    val fresh = (if (seen.isEmpty()) all.takeLast(1) else all).filter { it.name !in seen }
                    seen += all.map { it.name }
                    val runs = (follow.loggerMs ?: 0) >= LOGGER_WAIT_MS
                    // With the logger off the newest file is an old one.
                    if (runs) fresh.forEach { out.file(tar, it) }
                    return JSONObject().put("ms", SystemClock.elapsedRealtime() - began).put("logger_ms", follow.loggerMs ?: -1)
                        .put("logging", runs).put("files", if (runs) fresh.size else 0).put("archive", length)
                }
            } finally {
                fast(false)
                report.delete()
            }
        }

        /**
         * Starts a report, takes the vendor side's two files over and drops the report: once the vendor side writes in them, or, not
         * [alone], once it has been asked to, as it is busy with the one before.
         */
        private fun begin(alone: Boolean): Report = service.withLock {
            val busy = SystemClock.elapsedRealtime()
            while (!free()) {
                if (quit || SystemClock.elapsedRealtime() - busy > BUSY_MOST_MS) throw IOException("another bug report is being taken")
                Thread.sleep(250)
            }
            val said = File(DIR, "dumpstate_board.txt")
            val packed = File(DIR, "dumpstate_board.bin")
            said.delete()
            packed.delete()
            val report = Report(reports++ and 1)
            val service = service()
            val listener = Listener()
            val hush = hush()
            // Whose report a cancel would end is told by the caller alone, and the phone's own button has the same one.
            var ours = false
            try {
                start(service, listener)
                ours = true
                val asked = SystemClock.elapsedRealtime()
                while (!packed.exists() || alone && said.length() == 0L) {
                    listener.error?.let {
                        ours = false
                        throw IOException("the bug report was refused ($it)")
                    }
                    if (quit) throw IOException("left")
                    if (SystemClock.elapsedRealtime() - asked > BEGIN_MOST_MS) throw IOException("the bug report did not reach the vendor side")
                    Thread.sleep(5)
                }
                // The files are made right before the vendor side is called.
                if (!alone) Thread.sleep(ASKED_MS)
                if (!said.renameTo(report.text) || !packed.renameTo(report.pack)) throw IOException("the report's files could not be taken over")
            } finally {
                if (ours) runCatching { method(service, "cancelBugreport").invoke(service, SHELL_UID, SHELL) }
                hush?.destroyForcibly()
            }
            report
        }

        /**
         * A report of telephony vibrates as it starts, as root and past every setting. A repeating vibration of the same importance
         * is not interrupted by it; this one has no strength. It ends with its process ([HUSH] finds one left behind); calls and
         * alarms go before it.
         */
        private fun hush(): Process? = runCatching {
            ProcessBuilder(HUSH.split(' ') + listOf("waveform", "-r", "0", "-a", "500", "0", "500", "0"))
                .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
        }.getOrNull()

        private fun service(): Any {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "bugreport") as? IBinder
                ?: throw IOException("no bug report service")
            return Class.forName("android.os.IDumpstate\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
        }

        private fun method(of: Any, name: String): Method = of.javaClass.methods.firstOrNull { it.name == name } ?: throw IOException("this Android has no $name")

        /** The parameters differ between releases: told by their types, the numbers by their order (caller, mode, flags). */
        private fun start(service: Any, listener: Listener) {
            val call = method(service, "startBugreport")
            RandomAccessFile("/dev/null", "rw").use { report ->
                RandomAccessFile("/dev/null", "rw").use { picture ->
                    val numbers = ArrayDeque(listOf(SHELL_UID, TELEPHONY))
                    val files = ArrayDeque(listOf(report.fd, picture.fd))
                    val values = call.parameterTypes.map { type ->
                        when {
                            type == Int::class.javaPrimitiveType -> numbers.removeFirstOrNull() ?: 0
                            type == Boolean::class.javaPrimitiveType -> false
                            type == String::class.java -> SHELL
                            type == FileDescriptor::class.java -> files.removeFirstOrNull()
                            type.name == LISTENER -> listener.proxy(type)
                            else -> null
                        }
                    }
                    call.invoke(service, *values.toTypedArray())
                }
            }
        }

        // ── The processor ──

        private var isFast = false

        private fun fast(on: Boolean) {
            if (on == isFast) return
            isFast = on
            runCatching {
                if (on) fastMark.createNewFile()
                ProcessBuilder("cmd", "power", "set-fixed-performance-mode-enabled", on.toString()).redirectErrorStream(true).start().run {
                    inputStream.readBytes()
                    waitFor()
                }
                if (!on) fastMark.delete()
            }
        }

        // ── Events ──

        /** The modem's events out of the main log, from now on; the log level they need is set first. */
        private fun events() {
            val level = property(LOG_LEVEL)
            if (level != LEVEL && level != "V") {
                levelBefore = level
                runCatching { set.invoke(null, LOG_LEVEL, LEVEL) }.onFailure {
                    out.json(JSONObject().put("events", "the log level could not be set: ${((it as? InvocationTargetException)?.targetException ?: it)}"))
                    return
                }
            }
            var since = System.currentTimeMillis()
            while (!quit) {
                val why = runCatching {
                    val process = logcat ?: eventLines(since).also { logcat = it }
                    process.inputStream.bufferedReader().forEachLine { line ->
                        if ("[MINT]" in line || "[TEA]" in line) out.send(EVENT, line.toByteArray())
                    }
                    "ended with ${process.waitFor()}"
                }.getOrElse { it.toString() }
                if (quit) return
                out.json(JSONObject().put("events", "logcat: $why"))
                logcat = null
                since = System.currentTimeMillis()
                pause(AFTER_ERROR_MS)
            }
        }

        /** When bugreportd was first seen running while nothing in [DIR] changed; 0 when it was not. */
        private var stillSince = 0L

        /**
         * Nobody's report is under way. A report writes into [DIR] as it goes; a bugreportd started for a flush and never stopped
         * (its starter killed in between) only waits, for ever: stopped once it has been so for [STUCK_MS]. Under [service].
         */
        private fun free(): Boolean {
            if (property("init.svc.dumpstatez") == "running") return false
            if (property("init.svc.bugreportd") != "running") {
                stillSince = 0
                return true
            }
            val now = System.currentTimeMillis()
            val written = File(DIR).listFiles()?.maxOfOrNull { it.lastModified() } ?: 0L
            if (now - written < STUCK_MS) {
                stillSince = 0
                return false
            }
            if (stillSince == 0L) stillSince = now
            if (now - stillSince < STUCK_MS) return false
            stillSince = 0
            runCatching { set.invoke(null, "ctl.stop", "bugreportd") }
            out.json(JSONObject().put("events", "bugreportd had been waiting with nothing written for ${STUCK_MS / 60_000} min: stopped"))
            return false
        }

        private fun flushes() {
            while (!quit) {
                Thread.sleep(flushEvery)
                if (!service.tryLock()) continue
                try {
                    if (!free()) continue
                    set.invoke(null, "ctl.start", "bugreportd")
                    set.invoke(null, "ctl.stop", "bugreportd")
                } catch (failure: Exception) {
                    out.json(JSONObject().put("events", ((failure as? InvocationTargetException)?.targetException ?: failure).toString()))
                    return
                } finally {
                    service.unlock()
                }
            }
        }

        private val set: Method by lazy { properties.getMethod("set", String::class.java, String::class.java) }
        private val get: Method by lazy { properties.getMethod("get", String::class.java) }
        private val properties get() = Class.forName("android.os.SystemProperties")
        private fun property(name: String): String = runCatching { get.invoke(null, name) as String }.getOrDefault("")
    }

    /** How long the vendor side's part that collects the modem's log took, by the marks in its text. */
    internal class Sections(private val clock: () -> Long = SystemClock::elapsedRealtime) {
        private var at = 0L
        private var tail = ""
        private var startedAt = 0L
        var loggerMs: Long? = null
            private set

        fun read(text: File) {
            if (loggerMs != null) return
            val length = text.length()
            if (length <= at) return
            RandomAccessFile(text, "r").use { file ->
                file.seek(at)
                val bytes = ByteArray((length - at).coerceAtMost(4L shl 20).toInt())
                file.readFully(bytes)
                at += bytes.size
                take(String(bytes, Charsets.ISO_8859_1))
            }
        }

        fun take(more: String) {
            val text = tail + more
            if (startedAt == 0L && "Section start: $PART" in text) startedAt = clock()
            if ("Section end: $PART" in text) loggerMs = if (startedAt == 0L) 0 else clock() - startedAt
            tail = text.takeLast(MARK)
        }

        private companion object {
            const val PART = "dump_modemlog"
            const val MARK = 60
        }
    }

    /** Android's listener of a report: only a refusal is of interest. */
    private class Listener : Binder() {
        @Volatile
        var error: Int? = null
            private set

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == ON_ERROR) runCatching {
                data.enforceInterface(LISTENER)
                error = data.readInt()
            }
            reply?.writeNoException()
            return true
        }

        fun proxy(type: Class<*>): Any = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ -> if (method.name == "asBinder") this else null }
    }

    private const val SHELL = "com.android.shell"
    private const val LISTENER = "android.os.IDumpstateListener"

    /** IDumpstateListener.onError, after onProgress. */
    private const val ON_ERROR = IBinder.FIRST_CALL_TRANSACTION + 1

    /** IDumpstate.BUGREPORT_MODE_TELEPHONY: the shortest report with the vendor's part in it. */
    private const val TELEPHONY = 4

    /** The logger's stop takes 6 s and more; with nothing to stop the part is over in 1.1 s. */
    private const val LOGGER_WAIT_MS = 3_500L
    private const val BUSY_MOST_MS = 180_000L
    private const val BEGIN_MOST_MS = 15_000L
    private const val PASS_MOST_MS = 60_000L

    /** The vendor side writes its first words within milliseconds of being free. */
    private const val UNHEARD_MS = 8_000L
    private const val ASKED_MS = 150L
    private const val LEAVE_MS = 2_000L
    private const val AFTER_ERROR_MS = 15_000L
    private const val STILL_MS = 150L
    private const val STUCK_MS = 120_000L
    private const val LOOK_MS = 25L

    /** How the events are read; a reader left by a helper that was killed is found by it ([PixelLogSource.around]). */
    const val EVENT_LINES = "logcat -b main -v raw"

    /** The level [LOG_LEVEL] is set to. */
    private const val LEVEL = "D"
}
