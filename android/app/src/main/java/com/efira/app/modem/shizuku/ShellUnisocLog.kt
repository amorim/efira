package com.efira.app.modem.shizuku

import android.content.Context
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.DiagRecord
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RootFailure
import com.efira.app.modem.qc.toJson
import com.efira.app.modem.unisoc.UnisocTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.LongConsumer
import kotlin.concurrent.thread

/**
 * Live UNISOC modem log as the shell user: the phone's modem logger (`cplogctl`) writes raw modem logs into its ylog
 * folders (on current firmware `/data/ylog/modem/md_*.log`, older builds `/data/vendor/ylog/...`, and on a card under
 * `ylog`); the newest file found is followed and its SMP frames go through [UnisocTrace]. The trace's cells feed the
 * readings and its RRC/NAS messages go to [onLogs]. The logger is switched on only if it was off, and switched off
 * (with the files made) when reading stops, by [LoggerGuard] if the app is killed first.
 *
 * With [rawDiag] on (0 off, 1 standard, 2 everything) the frames also go to [onDiag] as they came: the protocol stack's, or the
 * physical layer's trace points too. What the logger itself writes does not depend on it.
 *
 * Root reads the modem's log [node] instead where it can ([readNode]), and follows the files where it cannot.
 */
internal class ShellUnisocLog(
    private val context: Context,
    private val runner: ShellRunner,
    private val onLogs: (List<QcLogRaw>) -> Unit,
    private val rawDiag: () -> Int = { 0 },
    private val onDiag: (DiagRecord) -> Unit = {},
    /** New cells were read. */
    private val onReading: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val node: UnisocNode? = null,
    pid: Int = android.os.Process.myPid(),
) {
    @Volatile
    var status: String? = null
        private set

    @Volatile
    private var latest: Reading.Cells? = null

    @Volatile
    private var latestAt = 0L

    @Volatile
    private var lastStatus: String? = null

    /** True while a log file is being followed, so messages keep arriving even without a serving cell. */
    @Volatile
    var live: Boolean = false
        private set

    /** The modem's chip and firmware, from the log's version frame once read this session. */
    @Volatile
    var chip: String? = null
        private set
    @Volatile
    var firmware: String? = null
        private set

    /** Blocks and records parsed this session. */
    @Volatile
    var blocks: Long = 0
        private set
    @Volatile
    var records: Long = 0
        private set

    /** The file being followed, or the last one this session followed. */
    @Volatile
    var logFile: String? = null
        private set

    private val guard = LoggerGuard("/data/local/tmp/efira-unisoc-log.${context.packageName}", pid, UNISOC_LOG_DIRS)
    private val radioGuard = RadioGuard(RadioGuard.mark(context), pid, 0)

    private val decoder by lazy { MessageDecoder { context.assets.open(it) } }

    /** True while the trace has supplied a recent cell reading. */
    fun hasFresh(now: Long = clock()): Boolean = latest != null && now - latestAt in -CLOCK_SKEW_MS..FRESH_MS

    /** The trace had the cells of every SIM Android named last. */
    @Volatile
    private var whole = false

    /** Whether Android is only asked for what the trace does not name: the cells of all SIMs come from the trace. */
    fun says(now: Long = clock()): Boolean = whole && hasFresh(now)

    /** [base] with the trace's cells ([merged]). */
    fun apply(base: Reading.Cells): Reading.Cells {
        val trace = latest ?: return base
        whole = covers(trace, base)
        return merged(trace, base)
    }

    fun stop() {
        live = false
        latest = null
        latestAt = 0
        chip = null
        firmware = null
        blocks = 0
        records = 0
        logFile = null
    }

    private fun say(line: String) {
        status = line
        if (lastStatus != line) {
            lastStatus = line
            ModemJournal.add(line)
        }
    }

    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            try {
                readSession()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                say("UNISOC log: ${failure.message ?: failure.javaClass.simpleName}")
            }
            if (currentCoroutineContext().isActive) delay(RETRY_MS)
        }
    }

    private suspend fun readSession() {
        // A previous run killed during a capability refresh may have left the SIM on its temporary mask.
        runCatching { runner.run(radioGuard.recover()) }
        if (node != null && readNode(node)) return
        val cplog = findCplog() ?: throw IOException("cplogctl not found")
        chip = null
        firmware = null
        blocks = 0
        records = 0
        logFile = null
        // Left on by a run of the app that ended with nobody to switch it off: ours, not the phone's owner's.
        runner.run(guard.recover(cplog))
        val wasOn = isOn(cplog)
        val baseline = if (wasOn) emptySet() else files().toSet()
        val owned = LinkedHashSet<String>()
        var turnedOn = false
        // Some builds save compressed modem logs; read them raw while this run owns the logger.
        val compressed = !wasOn && runCatching { runner.run("$cplog getcomp modem 2>&1 || true") }.getOrDefault("").contains("lz4", ignoreCase = true)
        var changedComp = false
        try {
            if (!wasOn) {
                if (compressed) changedComp = runCatching { runner.run("$cplog setcomp modem none 2>&1 || true") }.getOrDefault("").contains("OK", ignoreCase = true)
                runner.run(guard.arm(cplog))
                val reply = startLogging(cplog)
                if (!reply.contains("OK", ignoreCase = true)) throw IOException("cplogctl refused: ${reply.take(80)}")
                turnedOn = true
            }
            val pending = ArrayList<QcLogRaw>()
            val trace = UnisocTrace(decoder) { raw -> pending.add(raw) }
            val parser = FrameParser(
                trace, pending,
                { batch -> if (batch.isNotEmpty()) onLogs(batch) },
                { now -> publish(trace, now) },
            )

            var current: String
            var startOffset: Long
            if (wasOn) {
                val candidates = logs()
                val found = candidates.take(4).firstOrNull { looksLikeModem(it.path) }?.path ?: candidates.firstOrNull()?.path
                    ?: throw IOException("no modem log to follow (searched ylog folders)")
                current = found
                startOffset = sizeOf(found) ?: throw IOException("no size for $found")
                // The new bytes only; the modem clock from the file's 16-byte head.
                readHead(found)?.let { head ->
                    val sec = u32(head, 4)
                    val us = u32(head, 8)
                    val tick = u32(head, 12)
                    trace.clock(tick, wallMs(sec, us))
                }
            } else {
                val deadline = System.currentTimeMillis() + NEW_FILE_MS
                var found: String? = null
                while (currentCoroutineContext().isActive && System.currentTimeMillis() < deadline) {
                    val fresh = logs().firstOrNull { it.path !in baseline }?.path
                    if (fresh != null) {
                        found = fresh
                        break
                    }
                    delay(100)
                }
                if (found == null) throw IOException("cplogctl made no new modem log (searched ylog folders)")
                current = found
                startOffset = 0
                owned += found
                runner.run(guard.made(found))
            }
            live = true
            logFile = current
            say("UNISOC log: following $current through cplogctl")
            while (currentCoroutineContext().isActive) {
                val next = follow(cplog, current, startOffset, parser)
                if (next == null || next == current) {
                    if (currentCoroutineContext().isActive) throw IOException("the modem log closed")
                    return
                }
                // The logger rotated to a new file: drop the finished one if this session made it.
                if (current in owned) {
                    owned.remove(current)
                    runCatching { runner.run("rm -f ${current.asShellWord()}") }
                }
                if (!wasOn && next !in baseline) {
                    owned += next
                    runner.run(guard.made(next))
                }
                current = next
                logFile = current
                startOffset = 0
            }
        } finally {
            live = false
            withContext(NonCancellable + Dispatchers.IO) {
                if (turnedOn) runCatching { runner.run("$cplog setlog modem off") }
                if (changedComp) runCatching { runner.run("$cplog setcomp modem lz4") }
                for (file in owned) runCatching { runner.run("rm -f ${file.asShellWord()}") }
                if (!wasOn) runCatching { runner.run(guard.disarm()) }
            }
        }
    }

    /**
     * Reads the modem's log from its [node] until cancelled. False where its logger's files are to be followed instead: the phone's
     * owner has the logger on, and two readers would get a part of the log each, or the node gives nothing.
     */
    private suspend fun readNode(node: UnisocNode): Boolean {
        val cplog = findCplog()
        if (cplog != null) {
            runner.run(guard.recover(cplog))
            if (isOn(cplog)) return false
        }
        chip = null
        firmware = null
        blocks = 0
        records = 0
        logFile = null
        val pending = ArrayList<QcLogRaw>()
        val trace = UnisocTrace(decoder) { raw -> pending.add(raw) }
        val parser = FrameParser(trace, pending, { batch -> if (batch.isNotEmpty()) onLogs(batch) }, { now -> publish(trace, now) })
        try {
            val path = try {
                node.open()
            } catch (failure: IOException) {
                // Another app reads that node: its log would break off if the phone's logger took the modem's over.
                if ((failure as? RootFailure)?.reason == RootFailure.Reason.BUSY) throw failure
                say("UNISOC log: the modem's own node is not read (${failure.message})")
                return false
            }
            var heard = false
            var heardAt = clock()
            var askedAt = heardAt
            var readAt = 0L
            while (currentCoroutineContext().isActive) {
                val bytes = node.take()
                val now = clock()
                val ended = !node.more
                if (bytes.isNotEmpty()) {
                    heardAt = now
                    if (!heard) {
                        heard = true
                        live = true
                        logFile = path
                        say("UNISOC log: following $path")
                    }
                    parser.feed(bytes, bytes.size)
                    if (ended && now - readAt >= READING_MS || now - readAt >= 2 * READING_MS) {
                        readAt = now
                        parser.publishReading(now)
                    }
                } else if (now - heardAt >= NODE_QUIET_MS) {
                    if (!heard) {
                        say("UNISOC log: $path gave nothing")
                        return false
                    }
                    // Flight mode, or a modem that has restarted: its log output is then off again, and its ticks begin anew.
                    node.close()
                    node.open()
                    parser.anew()
                    heardAt = now
                }
                if (cplog != null && now - askedAt >= NODE_LOOK_MS) {
                    askedAt = now
                    if (isOn(cplog)) {
                        say("UNISOC log: the phone's logger was switched on")
                        return false
                    }
                }
                if (ended) delay(NODE_WAIT_MS)
            }
            return true
        } finally {
            live = false
            withContext(NonCancellable + Dispatchers.IO) {
                parser.finish()
                runCatching { node.close() }
            }
        }
    }

    private fun publish(trace: UnisocTrace, now: Long) {
        chip = trace.chip
        firmware = trace.firmware
        blocks = trace.blocks
        records = trace.records
        val reading = runCatching { trace.reading(now) }.getOrNull() ?: return
        latest = reading.copy(snapshot = reading.snapshot.copy(source = SourceKind.SHIZUKU))
        latestAt = now
        onReading()
        if (latestAt == now && status?.startsWith("UNISOC log: following") == true) {
            val fw = trace.firmware
            if (!fw.isNullOrBlank()) say("UNISOC log: ${trace.chip ?: "UNISOC"} ${fw.take(40)}, ${trace.blocks} blocks, ${trace.records} records")
        }
    }

    private suspend fun findCplog(): String? =
        runCatching {
            runner.run(
                "for p in /vendor/bin/cplogctl /system/bin/cplogctl /system_ext/bin/cplogctl /system/system_ext/bin/cplogctl " +
                    "/product/bin/cplogctl /odm/bin/cplogctl /system/xbin/cplogctl /vendor/xbin/cplogctl /vendor/bin/hw/cplogctl " +
                    "/vendor/bin/slogctl /system/bin/slogctl /system_ext/bin/slogctl; do " +
                    "[ -x \"\$p\" ] && { echo \"\$p\"; exit 0; }; done; " +
                    "p=\$(command -v cplogctl 2>/dev/null) && [ -n \"\$p\" ] && { echo \"\$p\"; exit 0; }; exit 1",
            ).lines().firstOrNull()?.trim()?.takeIf { it.startsWith("/") }
        }.getOrNull()

    private suspend fun isOn(cplog: String): Boolean = runCatching {
        val said = runner.run("$cplog state modem 2>/dev/null || true")
        ON_STATE.containsMatchIn(said) || said.trim().equals("on", ignoreCase = true)
    }.getOrDefault(false)

    /** Switches modem logging on; older cplogctl builds may take only `on` instead of the destination. */
    private suspend fun startLogging(cplog: String): String {
        val stor = runner.run("$cplog setlog modem stor 2>&1 || true").trim()
        if (stor.contains("OK", ignoreCase = true)) return stor
        val on = runner.run("$cplog setlog modem on 2>&1 || true").trim()
        if (on.contains("OK", ignoreCase = true)) return on
        return stor.ifEmpty { on }
    }

    /** One modem log file found in a ylog folder, by its modification time and size. */
    private data class LogFile(val path: String, val mtime: Long, val size: Long)

    private suspend fun logs(): List<LogFile> = runCatching {
        runner.run(DISCOVER).lineSequence().mapNotNull { line ->
            val parts = line.split('|', limit = 3)
            if (parts.size != 3) return@mapNotNull null
            val mtime = parts[0].trim().toLongOrNull() ?: return@mapNotNull null
            val size = parts[1].trim().toLongOrNull() ?: return@mapNotNull null
            val path = parts[2].trim()
            if (!isUnisocLogPath(path)) return@mapNotNull null
            LogFile(path, mtime, size)
        }.distinctBy { it.path }.sortedWith(compareByDescending<LogFile> { it.mtime }.thenByDescending { it.path }).toList()
    }.getOrDefault(emptyList())

    private suspend fun files(): List<String> = logs().map { it.path }

    private suspend fun newest(): String? = logs().firstOrNull()?.path

    private suspend fun sizeOf(path: String): Long? =
        runCatching { runner.run("/system/bin/stat -c %s ${path.asShellWord()} 2>/dev/null").trim().toLong() }.getOrNull()

    private suspend fun readHead(path: String): ByteArray? = runCatching {
        val said = runner.run("/system/bin/od -An -tx1 -N16 ${path.asShellWord()} 2>/dev/null").trim()
        val bytes = said.split(Regex("\\s+")).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
        if (bytes.size >= 16 && u32(bytes, 0) == MAGIC) bytes else null
    }.getOrNull()

    /** Whether the file starts as an SMP log: a 16-byte head then frames, or frames straight away. */
    private suspend fun looksLikeModem(path: String): Boolean = runCatching {
        val said = runner.run("/system/bin/od -An -tx1 -N64 ${path.asShellWord()} 2>/dev/null || true").trim()
        val bytes = said.split(Regex("\\s+")).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
        (bytes.size >= 4 && u32(bytes, 0) == SYNC) ||
            (bytes.size >= 20 && u32(bytes, 0) == MAGIC && u32(bytes, 16) == SYNC)
    }.getOrDefault(false)

    /**
     * Follows one file from [offset], returning the path of the newer file when the logger rotates, or null when the
     * stream closes.
     */
    private suspend fun follow(
        cplog: String,
        path: String,
        offset: Long,
        parser: FrameParser,
    ): String? {
        val errFile = "/data/local/tmp/efira-unisoc-follow.err"
        val script = followScript(path, offset, errFile)
        val tail = runner.start(arrayOf("/system/bin/sh", "-c", script))
        var reader: Thread? = null
        try {
            val next = CompletableDeferred<String?>()
            val stopped = AtomicReference<String?>(null)
            val lastReading = LongArray(1)
            val readBytes = AtomicLong(0)
            val lastBytes = AtomicLong(System.currentTimeMillis())
            reader = thread(name = "efira-unisoc-log", isDaemon = true) {
                try {
                    parser.begin()
                    tail.output.use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            parser.feed(buf, n)
                            readBytes.addAndGet(n.toLong())
                            lastBytes.set(System.currentTimeMillis())
                            // The logger writes in bursts, 0.6 s apart in standby: what a burst brought goes out as it ends.
                            val ended = input.available() == 0 && run { Thread.sleep(SETTLE_MS); input.available() == 0 }
                            val now = clock()
                            val since = now - lastReading[0]
                            if (ended && since >= READING_MS || since >= 2 * READING_MS) {
                                lastReading[0] = now
                                parser.publishReading(now)
                            } else if (ended) {
                                parser.publishMessages()
                            }
                        }
                    }
                } catch (failure: Throwable) {
                    stopped.set("${failure.javaClass.simpleName}: ${failure.message}")
                } finally {
                    parser.finish()
                    if (!next.isCompleted) next.complete(null)
                }
            }
            // The logger writes every 0.6 s at least, to one file: only a silence can be its rotation to the next, or its end. By
            // then the old file is read out, so nothing at the boundary is lost.
            return coroutineScope {
                val watcher = launch {
                    var asked = 0
                    while (isActive) {
                        delay(QUIET_LOOK_MS)
                        val quiet = System.currentTimeMillis() - lastBytes.get()
                        if (quiet < QUIET_MS) {
                            asked = 0
                            continue
                        }
                        val latest = newest()
                        if (latest != null && latest != path) {
                            val deadline = System.currentTimeMillis() + DRAIN_MS
                            while (readBytes.get() < (sizeOf(path) ?: 0) - offset && System.currentTimeMillis() < deadline && isActive) delay(40)
                            next.complete(latest)
                            break
                        }
                        // Switched off by someone else: the file grows no more, and is not followed for ever.
                        if (++asked % STATE_LOOKS == 0 && runCatching { isOn(cplog) }.getOrDefault(true).not()) {
                            stopped.set("the logger was switched off")
                            next.complete(null)
                            break
                        }
                        delay(QUIET_MS)
                    }
                }
                val found = try {
                    next.await()
                } finally {
                    watcher.cancel()
                }
                if (found == null) {
                    val said = runCatching { runner.run("cat $errFile 2>/dev/null || true").trim() }.getOrNull()
                    runCatching { runner.run("rm -f $errFile") }
                    throw IOException("the modem log closed (${stopped.get() ?: said?.ifEmpty { null } ?: "end of stream"})")
                }
                found
            }
        } finally {
            tail.stop()
            runCatching { reader?.join(2_000) }
            runCatching { runner.run("rm -f $errFile") }
        }
    }

    /** Reads SMP frames from the followed bytes and feeds [UnisocTrace]. */
    private inner class FrameParser(
        private val trace: UnisocTrace,
        private val pending: MutableList<QcLogRaw>,
        private val flush: (List<QcLogRaw>) -> Unit,
        private val onSample: (Long) -> Unit,
    ) {
        private var buf = ByteArray(1 shl 18)
        private var len = 0
        private var clocked = false
        private val raw = ByteArrayOutputStream()
        private var rawAt = 0L

        fun begin() {
            len = 0
        }

        /** The modem's ticks may have begun anew: the next block tells the time again. */
        fun anew() {
            clocked = false
        }

        fun publishMessages() = flushNow()

        fun publishReading(now: Long) {
            flushNow()
            onSample(now)
        }

        fun finish() {
            flushNow()
            handRaw()
        }

        /** Keeps the frame at [at] for the log's raw stream: an entry as the root helpers make it (modemd/stream_ring.h). */
        private fun keepRaw(at: Int, length: Int, now: Long) {
            val level = rawDiag()
            if (level <= 0 || level == 1 && UnisocTrace.isTrace(buf, at, length)) return
            if (raw.size() == 0) rawAt = now
            raw.write(RAW_FRAME)
            raw.write(0)
            for (k in 0 until 8) raw.write((now shr (8 * k)).toInt() and 0xFF)
            for (k in 0 until 4) raw.write((length shr (8 * k)) and 0xFF)
            raw.write(buf, at, length)
        }

        private fun handRaw() {
            if (raw.size() == 0) return
            onDiag(DiagRecord(rawAt, DiagRecord.UNISOC, raw.toByteArray()))
            raw.reset()
        }

        private fun flushNow() {
            if (pending.isEmpty()) return
            val batch = ArrayList(pending)
            pending.clear()
            flush(batch)
        }

        fun feed(chunk: ByteArray, n: Int) {
            val now = clock()
            trace.arrived(now)
            if (len + n > buf.size) {
                val grown = maxOf(buf.size * 2, len + n)
                buf = buf.copyOf(grown)
            }
            System.arraycopy(chunk, 0, buf, len, n)
            len += n
            var pos = 0
            while (pos < len) {
                val remaining = len - pos
                // A 16-byte head may precede frames at the start or after a modem restart.
                if (remaining >= 4 && u32(buf, pos) == MAGIC) {
                    if (remaining < 28) break
                    val after = frameAt(buf, pos + 16, len)
                    if (after > 0) {
                        val wall = wallMs(u32(buf, pos + 4), u32(buf, pos + 8))
                        trace.clock(u32(buf, pos + 12), wall)
                        clocked = true
                        pos += 16
                        continue
                    }
                    if (after == 0) break
                }
                if (remaining < 12) break
                if (u32(buf, pos) != SYNC) {
                    pos++
                    continue
                }
                val length = u16(buf, pos + 4)
                if (length < 9) {
                    pos++
                    continue
                }
                val total = length + 4
                if (remaining < total) break
                val sum0 = length + u16(buf, pos + 6) + u16(buf, pos + 8) + u16(buf, pos + 10)
                var fold = (sum0 and 0xFFFF) + (sum0 ushr 16)
                fold += fold ushr 16
                if ((fold and 0xFFFF) != 0xFFFF) {
                    pos++
                    continue
                }
                val channel = buf[pos + 6].toInt() and 0xFF
                val type = buf[pos + 7].toInt() and 0xFF
                val payload = buf.copyOfRange(pos + 12, pos + 12 + length - 8)
                // A log written without the 16-byte head: take the first block's tick as now, so the modem clock still
                // maps to wall time.
                if (!clocked && looksBlock(payload)) {
                    trace.clock(u32(payload, 16), now)
                    clocked = true
                }
                runCatching { trace.frame(channel, type, payload, LongConsumer { }) }
                keepRaw(pos, total, now)
                pos += total
            }
            if (pos > 0) {
                val left = len - pos
                System.arraycopy(buf, pos, buf, 0, left)
                len = left
            }
            flushNow()
            if (raw.size() >= RAW_BYTES || now - rawAt >= RAW_MS) handRaw()
        }

        /** Whether [b] is a payload shaped like a stack block (see [UnisocTrace]). */
        private fun looksBlock(b: ByteArray): Boolean =
            b.size >= 32 && (b[6].toInt() and 0xFF) == 0xF8 && u16(b, 4) == b.size && u32(b, 12) == 1_000L

        /** The frame at [at] of [n] bytes: total length, 0 if more bytes are needed, −1 if none. */
        private fun frameAt(b: ByteArray, at: Int, n: Int): Int {
            if (at + 12 > n) return 0
            if (u32(b, at) != SYNC) return -1
            val length = u16(b, at + 4)
            if (length < 9) return -1
            val total = length + 4
            if (at + total > n) return 0
            val sum0 = length + u16(b, at + 6) + u16(b, at + 8) + u16(b, at + 10)
            var fold = (sum0 and 0xFFFF) + (sum0 ushr 16)
            fold += fold ushr 16
            return if ((fold and 0xFFFF) == 0xFFFF) total else -1
        }
    }

    private fun wallMs(sec: Long, micros: Long): Long {
        // The head's timestamp is the phone's local time of day counted as UTC (see UnisocRaw).
        val localAsUtc = sec * 1_000L + micros / 1_000L
        return localAsUtc - TimeZone.getDefault().getOffset(localAsUtc)
    }

    internal companion object {
        /** Whether [trace] has cells of every SIM of [base]. */
        fun covers(trace: Reading.Cells, base: Reading.Cells): Boolean = base.snapshot.sims.all { sim -> trace.snapshot.sims.any { it.slot == sim.slot } }

        /**
         * [base], Android's reading, with the cells of [trace]: the levels and the carriers are the modem's, and of the same cell (by
         * channel and PCI) what the trace does not name stays Android's. The modem names a cell when it camps on it, which may be long
         * before the log began, and an EN-DC leg's width not at all.
         */
        fun merged(trace: Reading.Cells, base: Reading.Cells): Reading.Cells {
            val sims = base.snapshot.sims.associateByTo(LinkedHashMap()) { it.slot }
            val stats = HashMap(base.stats)
            for (sim in trace.snapshot.sims) {
                val android = sims[sim.slot]
                val cells = sim.cells.map { cell -> android?.cells?.firstOrNull { it.same(cell) }?.let { cell.filled(it) } ?: cell }
                fun khz(rat: Rat, channel: Long?, pci: Int?) = cells.firstOrNull { it.rat == rat && it.arfcn?.toLong() == channel && it.pci == pci }?.bandwidthKhz
                val diag = sim.diag?.let { diag ->
                    diag.copy(
                        carriers = diag.carriers.map { c -> if (c.bandwidthMhz != null) c else c.copy(bandwidthMhz = khz(Rat.LTE, c.earfcn, c.pci)?.let { it / 1_000.0 }) },
                        nr = diag.nr.map { c -> if (c.bandwidthMhz != null) c else c.copy(bandwidthMhz = khz(Rat.NR, c.arfcn, c.pci)?.let { it / 1_000 }) },
                    )
                }
                if (diag != null) stats[sim.slot] = diag.toJson().toString()
                sims[sim.slot] = android?.copy(mode = sim.mode, cells = cells, diag = diag, carriers = null) ?: sim.copy(cells = cells, diag = diag)
            }
            return trace.copy(
                snapshot = trace.snapshot.copy(source = SourceKind.SHIZUKU, takenAt = base.snapshot.takenAt, sims = sims.values.sortedBy { it.slot }),
                raw = base.raw, sdm = base.sdm, stats = stats,
            )
        }

        /**
         * The shell script that writes the file at [path] to its output from [offset] on, as it grows. tail -F asks for the size itself
         * (-f would use inotify, which SELinux refuses on ylog files): one process. Older toybox builds have no -s: there each new
         * span is copied by dd, a process a time, with a skip in 4 KiB blocks where it has no skip_bytes either.
         */
        internal fun followScript(path: String, offset: Long, errFile: String): String = """
            f=${path.asShellWord()}
            off=$offset
            exec 2>"$errFile"
            if /system/bin/tail --help 2>&1 | grep -q -e '-s SECONDS'; then
                exec /system/bin/tail -c +${'$'}((off + 1)) -F -s 0.05 "${'$'}f"
            fi
            bytes=0
            /system/bin/dd if=/dev/null of=/dev/null bs=1 iflag=skip_bytes,count_bytes skip=0 count=0 2>/dev/null && bytes=1
            while :; do
                sz=${'$'}(/system/bin/stat -c %s "${'$'}f" 2>/dev/null) || { sleep 0.15; continue; }
                if [ "${'$'}sz" -gt "${'$'}off" ]; then
                    n=${'$'}((sz - off))
                    if [ "${'$'}bytes" = 1 ]; then
                        /system/bin/dd if="${'$'}f" bs=65536 iflag=skip_bytes,count_bytes skip="${'$'}off" count="${'$'}n" 2>/dev/null
                    else
                        base=${'$'}((off / 4096))
                        skip=${'$'}((off % 4096))
                        blocks=${'$'}(((skip + n + 4095) / 4096))
                        /system/bin/dd if="${'$'}f" bs=4096 skip="${'$'}base" count="${'$'}blocks" 2>/dev/null | /system/bin/tail -c +${'$'}((skip + 1)) 2>/dev/null | /system/bin/head -c "${'$'}n" 2>/dev/null
                    fi
                    off=${'$'}sz
                fi
                sleep 0.15
            done
        """.trimIndent()

        /** GSM by its channel: Android often lacks the BSIC. */
        private fun RadioCell.same(other: RadioCell) = rat == other.rat && arfcn != null && arfcn == other.arfcn && (rat == Rat.GSM || pci != null && pci == other.pci)

        private fun RadioCell.filled(other: RadioCell): RadioCell {
            val named = mcc != null && mnc != null
            return copy(
                mcc = if (named) mcc else other.mcc, mnc = if (named) mnc else other.mnc, tac = tac ?: other.tac, cellId = cellId ?: other.cellId,
                band = band ?: other.band, bandwidthKhz = bandwidthKhz ?: other.bandwidthKhz, rssi = rssi ?: other.rssi, cqi = cqi ?: other.cqi,
                timingAdvance = timingAdvance ?: other.timingAdvance, timingAdvanceUs = timingAdvanceUs ?: other.timingAdvanceUs,
                csiRsrp = csiRsrp ?: other.csiRsrp, csiRsrq = csiRsrq ?: other.csiRsrq, csiSinr = csiSinr ?: other.csiSinr, networks = networks ?: other.networks,
            )
        }

        /** A frame in the raw stream, and how much of it, or how long, waits to be handed over. */
        const val RAW_FRAME = 0x74
        const val RAW_BYTES = 256 * 1024
        const val RAW_MS = 1_000L

        /** The logger's state is asked every so many looks for a new file. */
        const val STATE_LOOKS = 4

        const val MAGIC = 0x12345678L
        const val SYNC = 0x7E7E7E7EL
        const val NEW_FILE_MS = 8_000L
        const val RETRY_MS = 5_000L
        /** Longer than between two writes of the logger. */
        const val QUIET_MS = 800L
        const val QUIET_LOOK_MS = 100L
        const val DRAIN_MS = 1_500L
        const val READING_MS = 150L
        const val SETTLE_MS = 3L
        /**
         * The modem's own node: how long between two looks into it, how long it may give nothing before its output is switched on
         * anew, and how often the phone's logger is asked after.
         */
        const val NODE_WAIT_MS = 50L
        const val NODE_QUIET_MS = 10_000L
        const val NODE_LOOK_MS = 10_000L
        const val FRESH_MS = 6_000L
        const val CLOCK_SKEW_MS = 1_000L

        private val ON_STATE = Regex("""(?i)\b(?:mode|modem)\s*[:=]\s*on\b""")

        /** Lists modem logs in every known ylog folder, one `mtime|size|path` per line, oldest or newest alike. */
        private val DISCOVER: String = buildString {
            append("roots=\"")
            append(UNISOC_SCAN_ROOTS.joinToString(" "))
            append("\"\n")
            append("for s in /storage/* /mnt/media_rw/*; do [ -d \"\$s/ylog\" ] && roots=\"\$roots \$s/ylog\"; done\n")
            append("for r in \$roots; do\n")
            append("  [ -d \"\$r\" ] || continue\n")
            append("  for d in \"\$r\"")
            for (sub in UNISOC_LOG_SUBDIRS) append(" \"\$r/$sub\"")
            append("; do\n")
            append("    [ -d \"\$d\" ] || continue\n")
            append("    for f in \"\$d\"/md_* \"\$d\"/md-* \"\$d\"/md.* \"\$d\"/modem* \"\$d\"/smp_* \"\$d\"/*.smp \"\$d\"/armlog* \"\$d\"/arm_* \"\$d\"/arm-* \"\$d\"/dsp_* \"\$d\"/dsp-*; do\n")
            append("      [ -f \"\$f\" ] && /system/bin/stat -c '%Y|%s|%n' \"\$f\" 2>/dev/null\n")
            append("    done\n")
            append("    case \"\$d\" in\n")
            append("      ")
            append(UNISOC_LOG_SUBDIRS.joinToString("|") { "*/$it" })
            append(")\n")
            append("        for f in \"\$d\"/*.log \"\$d\"/*.bin \"\$d\"/*.dat \"\$d\"/*.raw; do\n")
            append("          [ -f \"\$f\" ] && /system/bin/stat -c '%Y|%s|%n' \"\$f\" 2>/dev/null\n")
            append("        done ;;\n")
            append("    esac\n")
            append("  done\n")
            append("done\n")
            append("exit 0\n")
        }
    }
}

/**
 * The folders YLog/slogmodem have written modem logs to across UNISOC builds: internal `/data/ylog` since YLog 4.x and
 * `/data/vendor/ylog` on Android 9–11, older config folders, and `/sdcard/ylog` when the storage was external. Card
 * roots under `/storage/<id>/ylog` are discovered by the shell command and not listed here.
 */
internal val UNISOC_LOG_ROOTS = listOf(
    "/data/ylog", "/data/vendor/ylog", "/cache/ylog", "/data/slogmodem", "/data/local/slogmodem",
    "/data/vendor/local/slogmodem", "/data/log", "/storage/emulated/0/ylog", "/sdcard/ylog", "/data/media/0/ylog",
)

/** Roots scanned for files; `/sdcard` and `/data/media/0` are aliases of `/storage/emulated/0` on modern Android. */
private val UNISOC_SCAN_ROOTS = UNISOC_LOG_ROOTS - setOf("/sdcard/ylog", "/data/media/0/ylog")

/** Subfolders that hold modem logs under a ylog root. */
internal val UNISOC_LOG_SUBDIRS = listOf("modem", "modem_log", "modem_logs", "md", "mdlog", "cp", "cp0", "cp1", "cp2", "cp_log", "smp")

/** Every fixed folder the reader looks in, for the logger guard's own cleanup when the app is killed. */
internal val UNISOC_LOG_DIRS: List<String> =
    UNISOC_SCAN_ROOTS.flatMap { root -> listOf(root) + UNISOC_LOG_SUBDIRS.map { "$root/$it" } }

private val UNISOC_SD_YLOG = Regex("""^/(?:storage|mnt/media_rw)/[A-Za-z0-9._-]+/ylog$""")
private val UNISOC_LOG_NAME = Regex("""[A-Za-z0-9._-]+""")
private val UNISOC_GENERIC_LOG = Regex("""[A-Za-z0-9._-]+\.(?:log|bin|dat|raw)""")

/** Whether [path] is a modem log file in one of the ylog folders the reader knows. */
internal fun isUnisocLogPath(path: String): Boolean {
    if (!path.startsWith("/") || path.contains("..") || path.any { it <= ' ' }) return false
    val slash = path.lastIndexOf('/')
    if (slash <= 0) return false
    val dir = path.substring(0, slash)
    val name = path.substring(slash + 1)
    if (name.isEmpty() || name[0] == '.' || !UNISOC_LOG_NAME.matches(name)) return false
    val parent = dir.substringAfterLast('/')
    val inSubdir = parent in UNISOC_LOG_SUBDIRS
    val fixed = UNISOC_LOG_ROOTS.any { dir == it || dir.startsWith("$it/") } && (dir in UNISOC_LOG_ROOTS || inSubdir)
    val removable = UNISOC_SD_YLOG.matches(dir) || (inSubdir && UNISOC_SD_YLOG.matches(dir.substringBeforeLast('/')))
    if (!fixed && !removable) return false
    val named = name.startsWith("md_") || name.startsWith("md-") || name.startsWith("md.") ||
        name.startsWith("modem") || name.startsWith("smp_") || name.startsWith("smp-") || name.endsWith(".smp") ||
        name.startsWith("armlog") || name.startsWith("arm_") || name.startsWith("arm-") || name.startsWith("dsp_") || name.startsWith("dsp-")
    return named || (inSubdir && UNISOC_GENERIC_LOG.matches(name))
}

private fun u16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

private fun u32(b: ByteArray, at: Int): Long = u16(b, at).toLong() or (u16(b, at + 2).toLong() shl 16)
