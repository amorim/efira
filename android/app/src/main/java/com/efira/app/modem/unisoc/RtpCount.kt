package com.efira.app.modem.unisoc

import com.efira.app.modem.RtpStream
import java.util.ArrayDeque
import kotlin.math.abs

/**
 * One direction of a call's speech, counted from the RTP headers (RFC 3550) of the packets between the modem's IMS stack
 * and the network. Only headers are read: the log holds the speech itself too.
 *
 * A stream begins with two packets in a row, so that no other UDP is taken for one. Silence sends a packet every eighth
 * frame: speech is a packet one 20 ms frame after the last with the same size.
 */
internal class RtpCount {
    private class Packet(val at: Long, val bytes: Int, val lost: Int)

    private class Head(val ssrc: Long, val number: Int, val stamp: Long, val type: Int, val payload: Int, val at: Long, val tick: Long)

    private var first: Head? = null
    private var last: Head? = null
    private val window = ArrayDeque<Packet>()
    private var clock = 0
    /** In ticks of [clock]. */
    private var jitter = 0.0
    private var total = 0L
    private var lost = 0L
    private var speech: Int? = null

    /**
     * The UDP payload at [from], [size] bytes long of which the log may hold fewer, at the modem's [tick] (ms). [clockOf]:
     * the SDP's clock for a payload type, 0 for one that is not speech, null if no SDP named it. False: no RTP.
     */
    fun take(b: ByteArray, from: Int, end: Int, size: Int, at: Long, tick: Long, clockOf: (Int) -> Int?): Boolean {
        count(head(b, from, end, size, at, tick) ?: return false, clockOf)
        return true
    }

    /** The same of a packet another reader has told apart: its [payload] in bytes, come at [at] ms. */
    fun take(ssrc: Long, number: Int, stamp: Long, type: Int, payload: Int, at: Long, clockOf: (Int) -> Int?) =
        count(Head(ssrc, number, stamp, type, payload, at, at), clockOf)

    private fun count(head: Head, clockOf: (Int) -> Int?) {
        val at = head.at
        val before = last
        val step = if (before == null || before.ssrc != head.ssrc) 0 else (head.number - before.number).toShort().toInt()
        if (before == null || before.ssrc != head.ssrc || abs(step) >= JUMP) {
            // Another stream: this one waits for its second packet.
            clear()
            first = head
            last = head
            return
        }
        if (step == 0) return
        if (total == 0L) {
            if (step != 1) {
                first = head
                last = head
                return
            }
            total = 1
            window += Packet(before.at, before.payload, 0)
        }
        total++
        if (step < 0) {
            // Late: counted as lost before.
            val found = if (lost > 0) 1 else 0
            lost -= found
            window += Packet(at, head.payload, -found)
            return
        }
        lost += step - 1
        window += Packet(at, head.payload, step - 1)
        while (window.isNotEmpty() && window.first().at < at - KEPT_MS) window.removeFirst()
        val named = clockOf(head.type)
        // Telephone events run in the same stream, at the speech's clock.
        if (named == 0) {
            last = Head(head.ssrc, head.number, head.stamp, before.type, before.payload, at, head.tick)
            return
        }
        if (named != null) clock = named else if (clock == 0) clock = measured(first!!, head)
        if (head.type != before.type) speech = null
        if (clock > 0) {
            val stamps = (head.stamp - before.stamp).toInt()
            val apart = abs((head.tick - before.tick).toInt() * (clock / 1_000.0) - stamps)
            if (apart < clock * 2) jitter += (apart - jitter) / 16
            if (step == 1 && stamps == clock / FRAMES && head.payload == before.payload) speech = head.payload
        }
        last = head
    }

    /** The stream over the second before [at]; null outside one, and until its clock is known. */
    fun stream(at: Long): RtpStream? {
        val last = last ?: return null
        if (total == 0L || clock == 0 || at - last.at !in 0..QUIET_MS) return null
        val now = window.filter { it.at in at - SPAN_MS + 1..at }
        return RtpStream(
            spanMs = (at - first!!.at + 1_000 / FRAMES).coerceIn(1L, SPAN_MS).toInt(), packets = now.size, bytes = now.sumOf { it.bytes }, lost = maxOf(0, now.sumOf { it.lost }),
            ssrc = last.ssrc, payloadBytes = last.payload, payloadType = last.type, jitterMs = jitter * 1_000 / clock, clockHz = clock, total = total,
            totalLost = lost, speechBytes = speech,
        )
    }

    fun clear() {
        first = null
        last = null
        window.clear()
        clock = 0
        jitter = 0.0
        total = 0
        lost = 0
        speech = null
    }

    private fun head(b: ByteArray, p: Int, end: Int, size: Int, at: Long, tick: Long): Head? {
        if (size < FIXED || p + FIXED > end || b.u8(p) shr 6 != 2) return null
        val type = b.u8(p + 1) and 0x7F
        // 64–95 are RTCP's packet types with the marker bit (RFC 5761 §4).
        if (type in 64..95) return null
        var length = FIXED + 4 * (b.u8(p) and 15)
        if (b.u8(p) and 0x10 != 0) {
            if (p + length + 4 > end) return null
            length += 4 + 4 * b.be16(p + length + 2)
        }
        if (length > size) return null
        return Head(b.be32(p + 8), b.be16(p + 2), b.be32(p + 4), type, size - length, at, tick)
    }

    /** The clock by the time stamps' pace over [MEASURED_MS] or more, where no SDP is in the log; 0 before that. */
    private fun measured(from: Head, to: Head): Int {
        val ms = (to.tick - from.tick).toInt()
        if (ms < MEASURED_MS) return 0
        val pace = (to.stamp - from.stamp).toInt() * 1_000.0 / ms
        return CLOCKS.firstOrNull { abs(pace - it) < it * 0.05 } ?: 0
    }

    companion object {
        private const val FIXED = 12
        private const val JUMP = 3_000
        private const val SPAN_MS = 1_000L
        private const val KEPT_MS = 3_000L
        private const val QUIET_MS = 2_000L
        private const val MEASURED_MS = 1_000
        private const val FRAMES = 50
        private val CLOCKS = intArrayOf(8_000, 16_000, 32_000, 48_000)

        private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF
        private fun ByteArray.be16(at: Int) = u8(at) shl 8 or u8(at + 1)
        private fun ByteArray.be32(at: Int) = be16(at).toLong() shl 16 or be16(at + 2).toLong()
    }
}
