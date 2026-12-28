package com.efira.app.remotemtk

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.mtk.MtkCall
import com.efira.app.speedtest.LocalNetwork
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Live status of the remote MediaTek TCP diagnostic stream. */
data class RemoteMtkStatus(
    val active: Boolean = false,
    val connecting: Boolean = false,
    val connected: Boolean = false,
    val endpoint: String = "",
    val hardware: String = "",
    val software: String = "",
    val ups: Int = -1,
    val filterSummary: String = "",
    val bytes: Long = 0,
    val rateBps: Long = 0,
    val frames: Long = 0,
    val records: Long = 0,
    val otaCount: Long = 0,
    val error: String = "",
)

/** Latest stored ICD or EM record snapshot for one round. */
internal class StoredRecord(
    val code: Int,
    val type: Int,
    val ageMs: Long,
    val data: ByteArray,
)

/** One streamed event or record (RACH, RRC state, SIP, etc.). */
internal class RecentEntry(
    val n: Long,
    val atMs: Long,
    val data: ByteArray,
)

/** One over-the-air signalling PDU extracted from a 0x15 / 0x14-wrapped trace record. */
internal class OtaEntry(
    val n: Long,
    val atMs: Long,
    val id: Long,
    val module: Int,
    val channel: Int,
    val before: ByteArray,
    val pdu: ByteArray,
)

/**
 * Pure-Kotlin parser for MediaTek's `0x10EFCAAC` frame stream, mirroring `android/modemd/efira-mtkd.c`.
 *
 * Thread-safe: the TCP reader thread calls [feed] while the polling coroutine reads snapshots via
 * [pullRecords], [pullRecent], [pullOta], [countedRtp], and [drainRawDiag].
 */
internal class MtkFrameParser(
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallMs: () -> Long = { System.currentTimeMillis() },
    private val rawDiagLevel: () -> Int = { 0 },
) {
    private val lock = Any()

    // Frame header reassembly
    private val head = ByteArray(16)
    private var headLen = 0
    private var payloadLeft = 0
    private var payloadRecords = false
    private var frameAt = -1

    // Data-frame record reassembly buffer (matches efira-mtkd.c RBUF = 256 KB)
    private val rbuf = ByteArray(RBUF_SIZE)
    private var rlen = 0

    // Agent request/reply handshake waiter (record type 0x12)
    private var waitActive = false
    private var waitDone = false
    private var waitSeq = 0
    private var waitExpect = 0
    private var waitData: ByteArray? = null

    // Stats
    var bytesTotal = 0L
        private set
    var framesTotal = 0L
        private set
    var framesBad = 0L
        private set
    var recordsTotal = 0L
        private set
    var otaTotal = 0L
        private set

    // Latest ICD & EM records by key (type shl 16 | code)
    private class RecSlot(val code: Int, val type: Int) {
        var atMono: Long = 0L
        var data: ByteArray = ByteArray(0)
        val histSize: Int = if (type != EM_TYPE && RemoteMtkIds.byCarrier(code)) RemoteMtkIds.histOf(code) else 0
        val histData: Array<ByteArray?> = if (histSize > 0) arrayOfNulls(histSize) else emptyArray()
        val histAt: LongArray = if (histSize > 0) LongArray(histSize) else LongArray(0)
        var histNext: Int = 0
    }

    private val recs = HashMap<Int, RecSlot>(128)

    // Streamed recent ring (1024 entries)
    private val recentRing = arrayOfNulls<RecentEntry>(RECENT_RING)
    private var recentNext = 1L

    // Streamed OTA ring (512 entries)
    private val otaRing = arrayOfNulls<OtaEntry>(OTA_RING)
    private var otaNext = 1L

    // RTP stream tracking from record 0x2300
    private class RtpStream {
        var used = false
        var stack = 0
        var ssrc = 0L
        var pt = 0
        var packets = 0L
        var bytes = 0L
        var firstSeq = 0
        var lastSeq = 0
        var cycles = 0L
        var lastMono = 0L
    }

    private val rtpStreams = Array(RTP_STREAMS) { RtpStream() }

    // Raw DIAG entry buffer ([u8 kind][u8 0][i64 wallMs][u32 len][bytes])
    private val rawBuf = ByteArrayOutputStream(64 * 1024)

    fun resetStream() = synchronized(lock) {
        headLen = 0
        payloadLeft = 0
        payloadRecords = false
        frameAt = -1
        rlen = 0
    }

    fun armWait(seq: Int, expect: Int) = synchronized(lock) {
        waitActive = true
        waitDone = false
        waitSeq = seq and 0xFF
        waitExpect = expect and 0xFF
        waitData = null
    }

    fun takeWaitResult(): ByteArray? = synchronized(lock) {
        if (waitDone) waitData else null
    }

    fun clearWait() = synchronized(lock) {
        waitActive = false
    }

    fun feed(buf: ByteArray, length: Int) {
        if (length <= 0) return
        val level = rawDiagLevel()
        synchronized(lock) {
            bytesTotal += length
            if (level >= 2) appendRaw(0x71, buf, 0, length)
            var off = 0
            var left = length
            while (left > 0) {
                if (payloadLeft > 0) {
                    var take = if (left < payloadLeft) left else payloadLeft
                    if (payloadRecords) {
                        if (take > RBUF_SIZE / 2) take = RBUF_SIZE / 2
                        if (rlen + take > RBUF_SIZE) {
                            rlen = 0
                            frameAt = -1
                        }
                        System.arraycopy(buf, off, rbuf, rlen, take)
                        rlen += take
                        if (frameAt > 0 && rlen - frameAt >= 4) {
                            if (isRecordHead(rbuf, frameAt)) {
                                System.arraycopy(rbuf, frameAt, rbuf, 0, rlen - frameAt)
                                rlen -= frameAt
                            }
                            frameAt = -1
                        }
                        if (frameAt <= 0) {
                            frameAt = -1
                            parseRecords(level)
                        }
                    }
                    payloadLeft -= take
                    off += take
                    left -= take
                    continue
                }

                head[headLen++] = buf[off++]
                left--
                while (headLen > 0 && !matchesMagicPrefix(head, headLen)) {
                    System.arraycopy(head, 1, head, 0, --headLen)
                }
                if (headLen < 16) continue

                val len = rd32le(head, 4)
                val kind = rd32le(head, 8)
                val check = rd32le(head, 12)
                if ((len xor kind xor FRAME_MAGIC) != check || len < 0 || len > FRAME_MAX) {
                    framesBad++
                    System.arraycopy(head, 1, head, 0, --headLen)
                    while (headLen > 0 && !matchesMagicPrefix(head, headLen)) {
                        System.arraycopy(head, 1, head, 0, --headLen)
                    }
                    continue
                }
                framesTotal++
                headLen = 0
                payloadLeft = len
                payloadRecords = (kind and 0xFFFF) == 0x10
                if (payloadRecords) frameAt = rlen
            }
        }
    }

    private fun parseRecords(diagLevel: Int) {
        var pos = 0
        while (rlen - pos >= 4) {
            val type = rbuf[pos].toInt() and 0xFF
            val len = (rbuf[pos + 1].toInt() and 0xFF) or
                ((rbuf[pos + 2].toInt() and 0xFF) shl 8) or
                ((rbuf[pos + 3].toInt() and 0xFF) shl 16)
            if ((type and 0xF0) == 0 || len < 4 || len > RBUF_SIZE / 2) {
                pos++
                continue
            }
            if (len > rlen - pos) break
            onRecord(rbuf, pos, len, diagLevel)
            pos += len
        }
        if (pos > 0) {
            if (pos < rlen) System.arraycopy(rbuf, pos, rbuf, 0, rlen - pos)
            rlen -= pos
        }
    }

    private fun onRecord(b: ByteArray, off: Int, len: Int, diagLevel: Int) {
        val type = b[off].toInt() and 0xFF
        recordsTotal++

        // Fast-path trace records (0x15, or 0x14 wrapping 0x15) to avoid allocations on text traces.
        if (type == 0x15) {
            if (onDhl(b, off, len) && diagLevel == 1) appendRaw(0x70, b, off, len)
            return
        }
        if (type == 0x14 && len >= 36 && (b[off + 24].toInt() and 0xFF) == 0x15 && rd24le(b, off + 25) == len - 24) {
            if (onDhl(b, off + 24, len - 24) && diagLevel == 1) appendRaw(0x70, b, off, len)
            return
        }
        if (diagLevel == 1 && type != 0x12 && type != 0x17) {
            appendRaw(0x70, b, off, len)
        }

        if (type == 0x12) {
            if (waitActive && !waitDone && len >= 12) {
                val rSeq = b[off + 5].toInt() and 0xFF
                val rType = b[off + 6].toInt() and 0xFF
                if ((waitExpect != 0 && rType == waitExpect) || (waitExpect == 0 && rSeq == waitSeq)) {
                    val copyLen = if (len < 4096) len else 4096
                    waitData = b.copyOfRange(off, off + copyLen)
                    waitDone = true
                }
            }
            return
        }
        if (type == 0x17) return

        // Engineering message (0x13)
        if (type == EM_TYPE && len >= 28) {
            val msg = rd32le(b, off + 20)
            if (msg < 0 || msg > 0xFFFF) return
            keepRecord(type, msg, b, off, len)
            if (len >= 60 && rd32le(b, off + 56) == EM_SIP) {
                keepRecent(b, off, len)
            }
            return
        }

        // ICD record (0x11 or 0x20)
        if ((type == 0x11 || type == 0x20) && len >= 8) {
            val code = rd16le(b, off + 6)
            if (code == 0x2300 && type == 0x11) onImsPacket(b, off, len)
            if (RemoteMtkIds.listed(code, RemoteMtkIds.RECORD_IDS)) {
                keepRecord(type, code, b, off, len)
                if (RemoteMtkIds.isStreamed(code)) keepRecent(b, off, len)
            } else {
                keepRecent(b, off, len)
            }
            return
        }

        keepRecent(b, off, len)
    }

    /** Extracts an OTA signalling message from a 0x15 trace record; returns true if OTA was present. */
    private fun onDhl(b: ByteArray, off: Int, len: Int): Boolean {
        if (len < 28 || (b[off + 5].toInt() and 0xFF) != 1) return false
        val bodyOff = off + 8
        val bodyLen = len - 8
        if ((b[bodyOff + 4].toInt() and 0xFF) != 0x0F) return false
        val limit = bodyLen - 12
        var s = 8
        while (s <= limit) {
            if (b[bodyOff + s] == PEER_0 &&
                b[bodyOff + s + 1] == PEER_1 &&
                b[bodyOff + s + 2] == PEER_2 &&
                b[bodyOff + s + 3] == PEER_3
            ) {
                val pduLen = rd16le(b, bodyOff + s + 10)
                if (pduLen <= 0 || s + 12 + pduLen > bodyLen) return false
                val traceId = rd32le(b, bodyOff).toLong() and 0xFFFFFFFFL
                val module = rd16le(b, bodyOff + 6)
                val channel = rd32le(b, bodyOff + s + 6)
                val beforeLen = (s - 8).coerceAtMost(OTA_BEFORE_MAX)
                val before = if (beforeLen > 0) b.copyOfRange(bodyOff + 8, bodyOff + 8 + beforeLen) else EMPTY_BYTES
                val copyPduLen = pduLen.coerceAtMost(OTA_MAX)
                val pdu = b.copyOfRange(bodyOff + s + 12, bodyOff + s + 12 + copyPduLen)
                val idx = (otaNext % OTA_RING).toInt()
                otaRing[idx] = OtaEntry(otaNext++, wallMs(), traceId, module, channel, before, pdu)
                otaTotal++
                return true
            }
            s++
        }
        return false
    }

    private fun keepRecord(type: Int, code: Int, b: ByteArray, off: Int, len: Int) {
        val key = (type shl 16) or code
        var slot = recs[key]
        if (slot == null) {
            if (recs.size >= MAX_CODES) return
            slot = RecSlot(code, type)
            recs[key] = slot
        }
        val copyLen = if (len < REC_MAX) len else REC_MAX
        val copy = b.copyOfRange(off, off + copyLen)
        val now = monoMs()
        slot.atMono = now
        slot.data = copy
        if (slot.histSize > 0) {
            val k = slot.histNext % slot.histSize
            slot.histData[k] = copy
            slot.histAt[k] = now
            slot.histNext++
        }
    }

    private fun keepRecent(b: ByteArray, off: Int, len: Int) {
        val copyLen = if (len < RECENT_MAX) len else RECENT_MAX
        val idx = (recentNext % RECENT_RING).toInt()
        recentRing[idx] = RecentEntry(recentNext++, wallMs(), b.copyOfRange(off, off + copyLen))
    }

    private fun onImsPacket(b: ByteArray, off: Int, len: Int) {
        if (len < 20 + 12 + 20 + 8 + 12) return
        val ipOff = off + 32
        var left = len - 32
        val ver = (b[ipOff].toInt() and 0xFF) ushr 4
        val headLen = when (ver) {
            6 -> {
                if (left < 40 || (b[ipOff + 6].toInt() and 0xFF) != 17) return
                40
            }
            4 -> {
                val ihl = (b[ipOff].toInt() and 0x0F) * 4
                if (ihl < 20 || left < ihl || (b[ipOff + 9].toInt() and 0xFF) != 17 || (b[ipOff + 6].toInt() and 0x1F) != 0 || b[ipOff + 7].toInt() != 0) return
                ihl
            }
            else -> return
        }
        val uOff = ipOff + headLen
        left -= headLen
        if (left < 20) return
        val ulen = ((b[uOff + 4].toInt() and 0xFF) shl 8) or (b[uOff + 5].toInt() and 0xFF)
        val rOff = uOff + 8
        val r0 = b[rOff].toInt() and 0xFF
        val pt = b[rOff + 1].toInt() and 0x7F
        if (ulen < 20 || (r0 ushr 6) != 2 || pt in 72..76) return
        var rtpHead = 12 + 4 * (r0 and 0x0F)
        if ((r0 and 0x10) != 0) {
            if (left - 8 < rtpHead + 4) return
            val extWords = ((b[rOff + rtpHead + 2].toInt() and 0xFF) shl 8) or (b[rOff + rtpHead + 3].toInt() and 0xFF)
            rtpHead += 4 + 4 * extWords
        }
        val payload = ulen - 8 - rtpHead
        if (payload < 0) return
        val seq = ((b[rOff + 2].toInt() and 0xFF) shl 8) or (b[rOff + 3].toInt() and 0xFF)
        val ssrc = (((b[rOff + 8].toLong() and 0xFF) shl 24) or
            ((b[rOff + 9].toLong() and 0xFF) shl 16) or
            ((b[rOff + 10].toLong() and 0xFF) shl 8) or
            (b[rOff + 11].toLong() and 0xFF))
        val stack = (b[off + 4].toInt() and 0xFF) ushr 4
        val now = monoMs()
        var target: RtpStream? = null
        var oldest = rtpStreams[0]
        for (s in rtpStreams) {
            if (s.used && s.ssrc == ssrc && s.stack == stack) {
                target = s
                break
            }
            if (!s.used || (oldest.used && s.lastMono < oldest.lastMono)) oldest = s
        }
        if (target == null) {
            target = oldest
            target.used = true
            target.stack = stack
            target.ssrc = ssrc
            target.firstSeq = seq
            target.lastSeq = seq
            target.cycles = 0
            target.packets = 0
            target.bytes = 0
        } else if (((seq - target.lastSeq) and 0xFFFF) < 0x8000) {
            if (seq < target.lastSeq) target.cycles++
            target.lastSeq = seq
        }
        target.pt = pt
        target.packets++
        target.bytes += payload
        target.lastMono = now
    }

    private fun appendRaw(kind: Int, b: ByteArray, off: Int, len: Int) {
        if (len <= 0 || rawBuf.size() + 14 + len > RAW_BUF_MAX) return
        val w = wallMs()
        val hdr = ByteArray(14)
        hdr[0] = kind.toByte()
        hdr[1] = 0
        for (i in 0 until 8) hdr[2 + i] = ((w ushr (8 * i)) and 0xFF).toByte()
        hdr[10] = (len and 0xFF).toByte()
        hdr[11] = ((len ushr 8) and 0xFF).toByte()
        hdr[12] = ((len ushr 16) and 0xFF).toByte()
        hdr[13] = ((len ushr 24) and 0xFF).toByte()
        rawBuf.write(hdr)
        rawBuf.write(b, off, len)
    }

    /** Latest ICD records matching [codes] (including carrier history) + EM records matching [emInfos]. */
    fun pullRecords(codes: Set<Int>, emInfos: Set<Int>): List<StoredRecord> = synchronized(lock) {
        val now = monoMs()
        val out = ArrayList<StoredRecord>(64)
        for (slot in recs.values) {
            if (slot.type == EM_TYPE) {
                if (slot.data.size >= 60 && rd32le(slot.data, 56) in emInfos) {
                    out += StoredRecord(slot.code, slot.type, (now - slot.atMono).coerceAtLeast(0L), slot.data)
                }
                continue
            }
            if (slot.code !in codes) continue
            if (slot.histSize > 0) {
                val count = if (slot.histNext < slot.histSize) slot.histNext else slot.histSize
                val start = if (slot.histNext < slot.histSize) 0 else slot.histNext % slot.histSize
                for (i in 0 until count) {
                    val k = (start + i) % slot.histSize
                    val d = slot.histData[k] ?: continue
                    out += StoredRecord(slot.code, slot.type, (now - slot.histAt[k]).coerceAtLeast(0L), d)
                }
            } else if (slot.data.isNotEmpty()) {
                out += StoredRecord(slot.code, slot.type, (now - slot.atMono).coerceAtLeast(0L), slot.data)
            }
        }
        out
    }

    /** Recent streamed entries strictly after [since], filtered to [codes] or EM [emInfos]. */
    fun pullRecent(since: Long, codes: Set<Int>, emInfos: Set<Int>): Pair<Long, List<RecentEntry>> = synchronized(lock) {
        val last = recentNext - 1
        if (last <= 0 || since >= last) return@synchronized last to emptyList()
        val start = maxOf(since + 1, last - RECENT_RING + 1, 1L)
        val out = ArrayList<RecentEntry>()
        var n = start
        while (n <= last) {
            val e = recentRing[(n % RECENT_RING).toInt()]
            if (e != null && e.n == n && e.data.isNotEmpty()) {
                val type = e.data[0].toInt() and 0xFF
                val match = when {
                    type == EM_TYPE -> e.data.size >= 60 && rd32le(e.data, 56) in emInfos
                    (type == 0x11 || type == 0x20) && e.data.size >= 8 -> rd16le(e.data, 6) in codes
                    else -> false
                }
                if (match) out += e
            }
            n++
        }
        last to out
    }

    /** OTA entries strictly after [since]. */
    fun pullOta(since: Long): Pair<Long, List<OtaEntry>> = synchronized(lock) {
        val last = otaNext - 1
        if (last <= 0 || since >= last) return@synchronized last to emptyList()
        val start = maxOf(since + 1, last - OTA_RING + 1, 1L)
        val out = ArrayList<OtaEntry>()
        var n = start
        while (n <= last) {
            val e = otaRing[(n % OTA_RING).toInt()]
            if (e != null && e.n == n) out += e
            n++
        }
        last to out
    }

    /** Active RTP streams counted from 0x2300 records, grouped by protocol stack. */
    fun countedRtp(freshMs: Long = 3_500L): Map<Int, List<MtkCall.Counted>> = synchronized(lock) {
        val now = monoMs()
        val out = HashMap<Int, ArrayList<MtkCall.Counted>>()
        for (s in rtpStreams) {
            if (!s.used || now - s.lastMono > freshMs) continue
            val expected = s.cycles * 65_536L + s.lastSeq - s.firstSeq + 1L
            val lost = (expected - s.packets).coerceAtLeast(0L)
            out.getOrPut(s.stack) { ArrayList() } += MtkCall.Counted(s.ssrc, s.pt, s.packets, s.bytes, lost)
        }
        out
    }

    fun drainRawDiag(): ByteArray? = synchronized(lock) {
        if (rawBuf.size() == 0) return@synchronized null
        val out = rawBuf.toByteArray()
        rawBuf.reset()
        out
    }

    companion object {
        const val FRAME_MAGIC: Int = 0x10EFCAAC
        private const val FRAME_MAX: Int = 4 shl 20
        private const val RBUF_SIZE: Int = 1 shl 18
        private const val MAX_CODES: Int = 512
        private const val REC_MAX: Int = 4096
        private const val RECENT_RING: Int = 1024
        private const val RECENT_MAX: Int = 16384
        private const val OTA_RING: Int = 512
        private const val OTA_MAX: Int = 32768
        private const val OTA_BEFORE_MAX: Int = 32
        private const val RTP_STREAMS: Int = 8
        private const val RAW_BUF_MAX: Int = 2 shl 20
        private const val EM_TYPE: Int = 0x13
        private const val EM_SIP: Int = 107

        private const val PEER_0: Byte = 0x8F.toByte()
        private const val PEER_1: Byte = 0x9A.toByte()
        private const val PEER_2: Byte = 0x9A.toByte()
        private const val PEER_3: Byte = 0x8D.toByte()

        private val MAGIC_BYTES = byteArrayOf(
            (FRAME_MAGIC and 0xFF).toByte(),
            ((FRAME_MAGIC ushr 8) and 0xFF).toByte(),
            ((FRAME_MAGIC ushr 16) and 0xFF).toByte(),
            ((FRAME_MAGIC ushr 24) and 0xFF).toByte(),
        )
        private val EMPTY_BYTES = ByteArray(0)

        private fun matchesMagicPrefix(b: ByteArray, len: Int): Boolean {
            val n = if (len < 4) len else 4
            for (i in 0 until n) if (b[i] != MAGIC_BYTES[i]) return false
            return true
        }

        private fun isRecordHead(b: ByteArray, off: Int): Boolean {
            val t = b[off].toInt() and 0xFF
            val n = rd24le(b, off + 1)
            return ((t in 0x11..0x17) || t == 0x20) && n in 8 until 65536
        }

        fun rd16le(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

        fun rd24le(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or ((b[off + 2].toInt() and 0xFF) shl 16)

        fun rd32le(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)

        fun wr32le(b: ByteArray, off: Int, v: Int) {
            b[off] = (v and 0xFF).toByte()
            b[off + 1] = ((v ushr 8) and 0xFF).toByte()
            b[off + 2] = ((v ushr 16) and 0xFF).toByte()
            b[off + 3] = ((v ushr 24) and 0xFF).toByte()
        }

        /** Builds an outbound MediaTek agent request frame (record 0x17 marker + record 0x12 request). */
        fun buildRequestFrame(type: Int, seq: Int, payload: ByteArray): ByteArray {
            val total = 12 + payload.size
            val frame = ByteArray(24 + total)
            val w0 = 0x12 or (total shl 8)
            val w1 = ((type and 0xFF) shl 16) or ((seq and 0xFF) shl 8)
            val payLen = total + 8
            wr32le(frame, 0, FRAME_MAGIC)
            wr32le(frame, 4, payLen)
            wr32le(frame, 8, 0xA010)
            wr32le(frame, 12, payLen xor 0xA010 xor FRAME_MAGIC)
            wr32le(frame, 16, 0x0817)
            wr32le(frame, 20, 0xE5CFDBAC.toInt())
            wr32le(frame, 24, w0)
            wr32le(frame, 28, w1)
            wr32le(frame, 32, w0 + w1)
            if (payload.isNotEmpty()) System.arraycopy(payload, 0, frame, 36, payload.size)
            return frame
        }

        /** Expected answer record-type byte for request [type], or 0 to match by sequence number. */
        fun expectedAnswerType(type: Int): Int = when (type) {
            1 -> 2
            3 -> 4
            5 -> 9
            7 -> 8
            else -> 0
        }
    }
}

/**
 * Background TCP client connecting to a MediaTek modem's built-in `emdlogger1` WiFi/TCP mode (`md_save_mode=4`),
 * performing the bidirectional logging-agent handshake and continuously feeding [MtkFrameParser].
 */
internal class RemoteMtkClient(
    private val context: Context? = null,
    private val rawDiagLevel: () -> Int = { 0 },
) {
    val parser = MtkFrameParser(rawDiagLevel = rawDiagLevel)

    private val _status = MutableStateFlow(RemoteMtkStatus())
    val status: StateFlow<RemoteMtkStatus> = _status

    @Volatile
    private var running = false

    @Volatile
    private var activeSocket: Socket? = null

    private var worker: Thread? = null
    private var seq = 0

    fun start(endpoint: String) {
        stop()
        val parsed = parseEndpoint(endpoint)
        if (parsed == null) {
            _status.value = RemoteMtkStatus(active = true, endpoint = endpoint, error = "Invalid host:port")
            return
        }
        val (host, port) = parsed
        val canonical = "$host:$port"
        running = true
        _status.value = RemoteMtkStatus(active = true, connecting = true, endpoint = canonical)
        worker = Thread({ runLoop(host, port, canonical) }, "efira-remotemtk").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { activeSocket?.close() }
        activeSocket = null
        worker?.interrupt()
        runCatching { worker?.join(1_500) }
        worker = null
        _status.value = RemoteMtkStatus()
    }

    private fun runLoop(host: String, port: Int, endpoint: String) {
        var backoffMs = 1_000L
        val readBuf = ByteArray(65536)
        while (running) {
            var sock: Socket? = null
            try {
                _status.value = _status.value.copy(active = true, connecting = true, connected = false, endpoint = endpoint, error = "")
                val target = resolveEndpoint(host, port)
                val s = Socket()
                activeSocket = s
                sock = s
                s.tcpNoDelay = true
                s.receiveBufferSize = 256 * 1024
                s.connect(target, CONNECT_TIMEOUT_MS)
                s.soTimeout = HANDSHAKE_READ_MS
                parser.resetStream()

                val hs = handshake(s, readBuf)
                backoffMs = 1_000L
                val info = listOf(hs.software, hs.hardware).filter { it.isNotEmpty() }.joinToString(" ")
                ModemJournal.add("Remote MediaTek ($endpoint): connected${if (info.isNotEmpty()) " ($info)" else ""}${if (hs.summary.isNotEmpty()) " · ${hs.summary}" else ""}")

                s.soTimeout = STREAM_READ_MS
                var rateMarkAt = System.nanoTime() / 1_000_000L
                var rateMarkBytes = parser.bytesTotal
                var rateBps = 0L
                var lastStatusAt = rateMarkAt

                _status.value = RemoteMtkStatus(
                    active = true,
                    connecting = false,
                    connected = true,
                    endpoint = endpoint,
                    hardware = hs.hardware,
                    software = hs.software,
                    ups = hs.ups,
                    filterSummary = hs.summary,
                    bytes = parser.bytesTotal,
                    rateBps = 0L,
                    frames = parser.framesTotal,
                    records = parser.recordsTotal,
                    otaCount = parser.otaTotal,
                    error = hs.warning,
                )

                val input = s.getInputStream()
                while (running) {
                    val got = try {
                        input.read(readBuf)
                    } catch (_: SocketTimeoutException) {
                        0
                    }
                    if (got < 0) throw IOException("Stream closed by router")
                    if (got > 0) parser.feed(readBuf, got)

                    val now = System.nanoTime() / 1_000_000L
                    val dt = now - rateMarkAt
                    if (dt >= 2_000L) {
                        rateBps = ((parser.bytesTotal - rateMarkBytes) * 1_000L) / dt
                        rateMarkAt = now
                        rateMarkBytes = parser.bytesTotal
                    }
                    if (now - lastStatusAt >= 1_000L) {
                        lastStatusAt = now
                        _status.value = _status.value.copy(
                            bytes = parser.bytesTotal,
                            rateBps = rateBps,
                            frames = parser.framesTotal,
                            records = parser.recordsTotal,
                            otaCount = parser.otaTotal,
                        )
                    }
                }
            } catch (e: Exception) {
                if (!running) break
                val localBlocked = LocalNetwork.blocked(e) || (context != null && !LocalNetwork.allowed(context) && isEperm(e))
                val msg = if (localBlocked) LocalNetwork.BLOCKED else e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                if (_status.value.error != msg) ModemJournal.add("Remote MediaTek ($endpoint): $msg")
                _status.value = _status.value.copy(active = true, connecting = false, connected = false, endpoint = endpoint, rateBps = 0L, error = msg)
                if (localBlocked) backoffMs = 1_000L
            } finally {
                runCatching { sock?.close() }
                if (activeSocket === sock) activeSocket = null
            }
            if (!running) break
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                break
            }
            backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private fun resolveEndpoint(host: String, port: Int): InetSocketAddress {
        val ctx = context ?: return InetSocketAddress(host, port)
        val all = try {
            InetAddress.getAllByName(host).toList()
        } catch (e: UnknownHostException) {
            if (!LocalNetwork.allowed(ctx) && LocalNetwork.localHost(host)) throw LocalNetwork.Blocked()
            throw e
        }
        val open = LocalNetwork.open(ctx, null, all)
        val address = open.firstOrNull { it is Inet4Address } ?: open.firstOrNull() ?: throw UnknownHostException(host)
        return InetSocketAddress(address, port)
    }

    private fun isEperm(error: Throwable): Boolean = generateSequence(error) { it.cause }.any { cause ->
        val errno = (cause as? ErrnoException)?.let { runCatching { it.errno }.getOrDefault(-1) } ?: -1
        (errno > 0 && errno == OsConstants.EPERM) || cause.message?.contains("EPERM", ignoreCase = true) == true
    }

    private class HandshakeResult(
        val hardware: String,
        val software: String,
        val ups: Int,
        val summary: String,
        val warning: String,
    )

    private fun handshake(sock: Socket, readBuf: ByteArray): HandshakeResult {
        val out = sock.getOutputStream()
        out.write(SYNC_BYTES)
        out.flush()

        var software = ""
        var hardware = ""
        var ups = -1
        var answered = false
        for (attempt in 0 until 3) {
            if (!running) break
            val reply = transact(sock, readBuf, type = 1, payload = EMPTY_BYTES, timeoutMs = 1_500)
            if (reply != null && reply.size >= 0x96) {
                // Match MediatekSource.kt: first 64 bytes are software ("MOLY.NR15..."), next 64 bytes are hardware ("MT6890").
                software = cString(reply, 20, 64)
                hardware = cString(reply, 84, 64)
                ups = ((reply[148].toInt() and 0xFF) shl 8) or (reply[149].toInt() and 0xFF)
                answered = true
                break
            }
        }
        if (!answered) {
            return HandshakeResult("", "", -1, "", "No logging-agent answer (check emdlogger1)")
        }

        val notes = ArrayList<String>(4)
        notes += setFilter(sock, readBuf, 3, "trace", IntArray(0))
        notes += setFilter(sock, readBuf, 4, "ota", RemoteMtkIds.OTA_IDS)
        notes += setFilter(sock, readBuf, 0, "event", RemoteMtkIds.EVENT_IDS)
        notes += setFilter(sock, readBuf, 1, "record", RemoteMtkIds.RECORD_IDS)
        if (running) transact(sock, readBuf, type = 3, payload = byteArrayOf(0), timeoutMs = 800)
        return HandshakeResult(hardware, software, ups, notes.joinToString("; "), "")
    }

    private fun setFilter(sock: Socket, readBuf: ByteArray, kind: Int, name: String, ids: IntArray): String {
        val ranges = filterRanges(sock, readBuf, kind) ?: return "$name: no ranges"
        var ok = 0
        var on = 0
        for ((start, end) in ranges) {
            if (!running) break
            val bitmapBytes = (end - start + 8) / 8
            if (bitmapBytes !in 1..1024) continue
            val ask = ByteArray(7 + bitmapBytes)
            ask[0] = 15
            ask[2] = kind.toByte()
            ask[3] = (start and 0xFF).toByte()
            ask[4] = ((start ushr 8) and 0xFF).toByte()
            ask[5] = (end and 0xFF).toByte()
            ask[6] = ((end ushr 8) and 0xFF).toByte()
            for (id in ids) {
                if (id in start..end) {
                    val bit = id - start
                    ask[7 + (bit ushr 3)] = (ask[7 + (bit ushr 3)].toInt() or (1 shl (bit and 7))).toByte()
                    on++
                }
            }
            if (transact(sock, readBuf, type = 7, payload = ask, timeoutMs = 600) != null) ok++
        }
        return "$name: $ok/${ranges.size} ($on on)"
    }

    private fun filterRanges(sock: Socket, readBuf: ByteArray, kind: Int): List<Pair<Int, Int>>? {
        val ask = byteArrayOf(1, kind.toByte(), 0)
        for (attempt in 0 until 3) {
            if (!running) return null
            val reply = transact(sock, readBuf, type = 5, payload = ask, timeoutMs = 600) ?: continue
            if (reply.size < 24) continue
            val p0 = reply[20].toInt() and 0xFF
            val at = if (p0 == 2) 2 else 1
            val count = reply[20 + at].toInt() and 0xFF
            val ranges = ArrayList<Pair<Int, Int>>(count)
            for (i in 0 until count) {
                val off = 20 + at + 2 + 4 * i
                if (off + 4 > reply.size) break
                val start = MtkFrameParser.rd16le(reply, off)
                val end = MtkFrameParser.rd16le(reply, off + 2)
                if (end >= start) ranges += start to end
            }
            return ranges
        }
        return null
    }

    private fun transact(sock: Socket, readBuf: ByteArray, type: Int, payload: ByteArray, timeoutMs: Int): ByteArray? {
        val curSeq = (seq++) and 0xFF
        val expect = MtkFrameParser.expectedAnswerType(type)
        val frame = MtkFrameParser.buildRequestFrame(type, curSeq, payload)
        parser.armWait(curSeq, expect)
        try {
            val out = sock.getOutputStream()
            out.write(frame)
            out.flush()
            val input = sock.getInputStream()
            val deadline = System.nanoTime() / 1_000_000L + timeoutMs
            while (running) {
                parser.takeWaitResult()?.let { return it }
                if (System.nanoTime() / 1_000_000L >= deadline) return null
                val got = try {
                    input.read(readBuf)
                } catch (_: SocketTimeoutException) {
                    0
                }
                if (got < 0) throw IOException("Stream closed during handshake")
                if (got > 0) parser.feed(readBuf, got)
            }
            return null
        } finally {
            parser.clearWait()
        }
    }

    companion object {
        const val DEFAULT_ENDPOINT = "192.168.91.1:10001"
        const val DEFAULT_PORT = 10001

        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val HANDSHAKE_READ_MS = 100
        private const val STREAM_READ_MS = 500
        private const val MAX_BACKOFF_MS = 5_000L

        private val SYNC_BYTES = byteArrayOf(0xAC.toByte(), 0xDB.toByte(), 0xCF.toByte(), 0xE5.toByte())
        private val EMPTY_BYTES = ByteArray(0)

        /** Parses `host:port` (or bare `host`, defaulting to port 10001). */
        fun parseEndpoint(raw: String): Pair<String, Int>? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val colon = trimmed.lastIndexOf(':')
            return if (colon > 0 && trimmed.indexOf(':') == colon) {
                val host = trimmed.substring(0, colon).trim()
                val port = trimmed.substring(colon + 1).trim().toIntOrNull() ?: return null
                if (host.isEmpty() || port !in 1..65535) null else host to port
            } else {
                trimmed to DEFAULT_PORT
            }
        }

        private fun cString(b: ByteArray, off: Int, maxLen: Int): String {
            var end = off
            val limit = minOf(off + maxLen, b.size)
            while (end < limit && b[end].toInt() != 0) end++
            return String(b, off, end - off, Charsets.UTF_8).trim()
        }
    }
}
