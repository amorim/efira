package com.efira.app.modem.log

import com.efira.app.modem.unisoc.UnisocTrace
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.time.Instant
import java.time.ZoneId

/**
 * Exports a log's raw DIAG ([DiagRecord]) as a file other tools read: Qualcomm as a QMDL, Shannon as the frames its DM
 * port sent, back to back (".sdmraw"), MediaTek as its logger port's frames ([MUXRAW]: MediaTek's ELT opens such a file
 * only under this extension).
 *
 * QMDL: every log and event is a DIAG packet in an HDLC frame. A log is 0x10, 0, its length (u16), then the log from
 * its own length field; an event is 0x60, its length (u16) and the event as sent. A SIM's packet goes inside the
 * multi-SIM header (0x98, 1, 0, 0, then the SIM as u32 from 1); a log of another subscription, which the helper doesn't
 * read further (efira-70), keeps its own number there. A frame is the packet plus its CRC-16/X.25 (low byte first),
 * with 0x7E and 0x7D escaped as 0x7D and the byte XOR 0x20, then 0x7E.
 *
 * The MediaTek file is what the modem's logger port gives (modemd/efira-mtkd.c), so the same tools read it as they
 * read the phone's own logs once unpacked: frames of u32 0x10EFCAAC, u32 payload length, u32 kind, u32 XOR of the
 * three. "Everything" is those bytes as read; "Standard" records go back into data frames (kind 0x10), one per helper
 * reply. Without the agent, a Helio's md_monitor traps go out as md_monitor sent them (u32 0xF4E8CDAE, u16 0xCAAC,
 * u32 length), and records from its classic trace as they were.
 *
 * UNISOC goes out as the phone's own log files are: a 16-byte head ([SmpHeads]), then the SMP frames as they came.
 */
object DiagExport {
    const val QMDL = "qmdl"
    const val SDMRAW = "sdmraw"
    const val MUXRAW = "muxraw"
    const val SMPRAW = "smpraw"

    /** The export extension for [channel]'s raw DIAG ([QMDL], [SDMRAW], [MUXRAW], [SMPRAW]); null if none. */
    fun extension(channel: FileChannel, opened: OpenedLog = LogFormat.open(channel)): String? {
        val first = opened.diag.firstOrNull() ?: return null
        val record = LogFormat.records(channel, first).firstOrNull { it is DiagRecord } as DiagRecord? ?: return null
        return when (record.source) {
            DiagRecord.SHANNON -> SDMRAW
            DiagRecord.MEDIATEK -> MUXRAW
            DiagRecord.UNISOC -> SMPRAW
            else -> QMDL
        }
    }

    /** Writes [channel]'s raw DIAG to [out] in the [extension] format; [progress] 0 to 1. Returns the entry count. */
    fun write(channel: FileChannel, out: OutputStream, opened: OpenedLog = LogFormat.open(channel), progress: (Float) -> Unit = {}): Long {
        val sink = BufferedOutputStream(out, 256 * 1024)
        val frame = Frame(sink)
        val records = MtkRecords(sink)
        val heads = SmpHeads(sink, runs(channel, opened), opened.meta.zone)
        var count = 0L
        opened.diag.forEachIndexed { index, chunk ->
            for (record in LogFormat.records(channel, chunk)) {
                if (record !is DiagRecord) continue
                val b = record.entries
                var at = 0
                while (at + ENTRY <= b.size) {
                    val kind = b[at].toInt() and 0xFF
                    val sim = b[at + 1].toInt() and 0xFF
                    val length = u32(b, at + 10)
                    val data = at + ENTRY
                    if (length < 0 || data + length > b.size) break
                    if (kind != KIND_MTK_RECORD) records.flush()
                    when (kind) {
                        KIND_LOG -> frame.packet(sim, byteArrayOf(0x10, 0, length.toByte(), (length shr 8).toByte()), b, data, length)
                        KIND_EVENT -> frame.packet(sim, byteArrayOf(0x60, length.toByte(), (length shr 8).toByte()), b, data, length)
                        KIND_SDM, KIND_MTK_BYTES, KIND_MTK_CLASSIC, KIND_UNISOC_BYTES -> sink.write(b, data, length)
                        KIND_UNISOC_SMP -> {
                            heads.before(b, data, length)
                            sink.write(b, data, length)
                        }
                        KIND_MTK_RECORD -> records.add(b, data, length)
                        KIND_MTK_TRAP -> {
                            val head = ByteArray(10)
                            put32(head, 0, MCP_MAGIC)
                            head[4] = (MCP_TRAPS and 0xFF).toByte()
                            head[5] = (MCP_TRAPS ushr 8).toByte()
                            put32(head, 6, length)
                            sink.write(head)
                            sink.write(b, data, length)
                        }
                        else -> {}
                    }
                    count++
                    at = data + length
                }
                records.flush()
            }
            progress((index + 1f) / opened.diag.size)
        }
        sink.flush()
        return count
    }

    /** Writes DIAG packets as HDLC frames to [out]. */
    private class Frame(private val out: OutputStream) {
        private var buffer = ByteArray(70_000)
        private var n = 0
        private var crc = 0xFFFF

        private fun put(value: Int) {
            val b = value and 0xFF
            crc = (crc ushr 8) xor CRC_TABLE[(crc xor b) and 0xFF]
            escaped(b)
        }

        private fun escaped(b: Int) {
            if (n + 2 > buffer.size) buffer = buffer.copyOf(buffer.size * 2)
            if (b == 0x7E || b == 0x7D) {
                buffer[n++] = 0x7D
                buffer[n++] = (b xor 0x20).toByte()
            } else {
                buffer[n++] = b.toByte()
            }
        }

        fun packet(sim: Int, head: ByteArray, data: ByteArray, from: Int, length: Int) {
            n = 0
            crc = 0xFFFF
            if (sim != 0) for (b in intArrayOf(0x98, 1, 0, 0, sim, 0, 0, 0)) put(b)
            for (b in head) put(b.toInt())
            for (i in from until from + length) put(data[i].toInt())
            val done = crc.inv() and 0xFFFF
            escaped(done and 0xFF)
            escaped(done ushr 8)
            if (n + 1 > buffer.size) buffer = buffer.copyOf(buffer.size + 1)
            buffer[n++] = 0x7E
            out.write(buffer, 0, n)
        }
    }

    /** Gathers MediaTek records into a logger-port data frame, as the agent sends them. */
    private class MtkRecords(private val out: OutputStream) {
        private val payload = java.io.ByteArrayOutputStream(1 shl 20)

        fun add(b: ByteArray, from: Int, length: Int) = payload.write(b, from, length)

        fun flush() {
            if (payload.size() == 0) return
            val head = ByteArray(16)
            put32(head, 0, FRAME_MAGIC)
            put32(head, 4, payload.size())
            put32(head, 8, 0x10)
            put32(head, 12, FRAME_MAGIC xor payload.size() xor 0x10)
            out.write(head)
            payload.writeTo(out)
            payload.reset()
        }
    }

    /** A run of the UNISOC modem, whose tick starts anew with it: when it was at tick 0, when its first block was read (ms since 1970). */
    private class Run(var start: Long, val readAt: Long)

    /** Whether a block at [tick] after one at [last] says the modem started anew. Blocks come in order, but for a few ms. */
    private fun anew(tick: Long, last: Long) = tick < last - 5_000

    /**
     * The modem's runs in a UNISOC log; empty for the other modems. A frame is stamped when it was read, after the modem
     * made it: a run's least difference between the two is the nearest.
     */
    private fun runs(channel: FileChannel, opened: OpenedLog): List<Run> {
        val runs = ArrayList<Run>()
        var last = 0L
        for (chunk in opened.diag) {
            for (record in LogFormat.records(channel, chunk)) {
                if (record !is DiagRecord) continue
                if (record.source != DiagRecord.UNISOC) return emptyList()
                val b = record.entries
                var at = 0
                while (at + ENTRY <= b.size) {
                    val length = u32(b, at + 10)
                    val data = at + ENTRY
                    if (length < 0 || data + length > b.size) break
                    val tick = if (b[at].toInt() and 0xFF == KIND_UNISOC_SMP) UnisocTrace.tick(b, data, length) else -1
                    if (tick >= 0) {
                        val readAt = u32(b, at + 2).toLong().and(0xFFFFFFFFL).or(u32(b, at + 6).toLong() shl 32)
                        if (runs.isEmpty() || anew(tick, last)) runs += Run(readAt - tick, readAt) else runs.last().let { it.start = minOf(it.start, readAt - tick) }
                        last = tick
                    }
                    at = data + length
                }
            }
        }
        return runs
    }

    /**
     * The head of a UNISOC log file, before the first frame and again where the modem started anew: u32 0x12345678, u32
     * seconds and u32 microseconds of the local time in [zone] (counted as if it were UTC), u32 the modem's tick then.
     */
    private class SmpHeads(private val out: OutputStream, private val runs: List<Run>, private val zone: String) {
        private var run = -1
        private var last = 0L

        fun before(b: ByteArray, data: Int, length: Int) {
            if (runs.isEmpty()) return
            if (run < 0) head(runs[++run])
            val tick = UnisocTrace.tick(b, data, length)
            if (tick < 0) return
            if (anew(tick, last)) head(runs[++run])
            last = tick
        }

        private fun head(run: Run) {
            // The first blocks may be minutes older than the recording: it began when they were read.
            val ms = run.readAt
            val offset = runCatching { ZoneId.of(zone) }.getOrDefault(ZoneId.of("UTC")).rules.getOffset(Instant.ofEpochMilli(ms))
            val local = ms + offset.totalSeconds * 1_000L
            val head = ByteArray(16)
            put32(head, 0, SMP_MAGIC)
            put32(head, 4, Math.floorDiv(local, 1_000L).toInt())
            put32(head, 8, Math.floorMod(local, 1_000L).toInt() * 1_000)
            put32(head, 12, (run.readAt - run.start).toInt())
            out.write(head)
        }
    }

    private fun put32(b: ByteArray, at: Int, value: Int) {
        for (i in 0 until 4) b[at + i] = (value ushr (8 * i)).toByte()
    }

    private fun u32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    /** Entry header size in the helpers' stream (modemd/stream_ring.h), and the entry kinds. */
    private const val ENTRY = 14
    private const val KIND_LOG = 0x10
    private const val KIND_EVENT = 0x60
    private const val KIND_SDM = 0x7F
    private const val KIND_MTK_RECORD = 0x70
    private const val KIND_MTK_BYTES = 0x71
    private const val KIND_MTK_TRAP = 0x72
    private const val KIND_MTK_CLASSIC = 0x73
    private const val KIND_UNISOC_SMP = 0x74
    private const val KIND_UNISOC_BYTES = 0x75

    /** Frame magics: the MediaTek logger port's, and md_monitor's. */
    private const val FRAME_MAGIC = 0x10EFCAAC
    private const val MCP_MAGIC = 0xF4E8CDAE.toInt()
    private const val MCP_TRAPS = 0xCAAC
    private const val SMP_MAGIC = 0x12345678

    /** CRC-16/X.25, reflected (polynomial 0x8408). */
    private val CRC_TABLE = IntArray(256) { index ->
        var c = index
        repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
        c
    }
}
