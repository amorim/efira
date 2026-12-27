package com.efira.app.modem.unisoc

import com.efira.app.modem.asn1.RlcMacTree
import com.efira.app.modem.qc.DiagGprs
import com.efira.app.modem.qc.DiagGsm
import com.efira.app.modem.qc.GprsTbf
import com.efira.app.modem.qc.GsmDedicatedChannel
import com.efira.app.modem.qc.GsmReselection
import com.efira.app.modem.qc.GsmSpeech

/**
 * 2G in a UNISOC modem's log: the signals of module 0xA8, from the stack and layer 1. All little-endian; [n] is an offset in the body.
 *
 *  - 0x0010, every 2 s: the cells kept for reselection, the serving one first: from [8] 7 entries of 14 bytes, u16 1 when taken, u16
 *    ARFCN, u8 BSIC, u8 RXLEV, i16 C1, i16 C2 (both 0 until they are computed);
 *  - 0x0001 and 0x0003: a layer 3 message sent and received on a dedicated channel, [12] u32 length, [16] itself; 0x0002: a measurement
 *    report, [16] u32 length, [20] itself; 0x0006: a block of the paging and access grant channels, [16] u32 frame number, [20] 23 octets, told to
 *    two tasks; 0x020B: an access, [5] u8 the request, [12] u8 1 for a packet one, whose request is not there, [13] u8 1 in a copy;
 *  - 0x015C: a layer 2 block sent; of those with [8] u32 0, the SACCH's, [16] is its layer 1 header (TS 44.004 7.2): the power level, the timing advance;
 *  - 0x0007: the radio blocks received in one block period, a timeslot each, from [32] 176 bytes: +16 u32 which halves failed (1, 2, 3 both or
 *    the whole), +24 u32 0 for a control block, 9–17 MCS-1–9, +28 the block, MAC header first;
 *  - 0x0178: a data block sent: [8] u32 frame number, [12] u32 5 for a new one, else sent again, [28] u8 9–17 as above; 0x0008: a control block sent, [28] itself;
 *  - 0x01CE: an LLC frame received, [12] u32 its length; 0x0198: one sent, [28] u32.
 *
 * The coding schemes are those of the blocks' own CPS field (TS 44.060 10.4.8a).
 */
internal class UnisocGsm(private val say: (Long, Int, ByteArray) -> Unit) {
    class Cell(val at: Long, val arfcn: Int, val bsic: Int, val rxLev: Int, val c1: Int, val c2: Int) {
        val dbm: Double get() = rxLev - 110.0
    }

    private var cells = emptyList<Cell>()

    /** What the dedicated channel is, by the network's messages. */
    private class Channel(val at: Long, val type: Int?, val sub: Int?, val slot: Int, val tsc: Int, val maio: Int?, val hsn: Int?, val arfcn: Int?, val mode: Int?, val codecs: Int? = null)

    private class Sacch(val at: Long, val level: Int, val advance: Int)

    /** RXLEV and RXQUAL over all frames and over those always sent; null where the phone called them not valid. */
    private class Heard(val at: Long, val levFull: Int?, val levSub: Int?, val qualFull: Int?, val qualSub: Int?, val dtx: Boolean)

    private var channel: Channel? = null
    private var cipher: Int? = null
    private var sacch: Sacch? = null
    private var heard: Heard? = null
    private var asked: Pair<Long, Int>? = null

    /** The packet channel's timing advance and downlink timeslots (bit 7 − number, as in [GprsTbf]), as the network last told them. */
    private var packetAdvance: Int? = null
    private var packetSlots = 0
    private var grantedFrame = -1L

    /** What went on the packet channel in a tenth of a second. */
    private class Bin(val at: Long) {
        var llcDown = 0
        var llcUp = 0
        val down = IntArray(SCHEMES)
        val up = IntArray(SCHEMES)
        var upAgain = 0
        var rlcDown = 0
        var rlcUp = 0
        /** The most timeslots with data in one block period. */
        var slotsDown = 0
        val framesUp = HashMap<Long, Int>()
    }

    private val bins = ArrayDeque<Bin>()

    private fun bin(at: Long): Bin {
        val start = at / BIN_MS * BIN_MS
        bins.lastOrNull { it.at == start }?.let { return it }
        return Bin(start).also {
            bins.addLast(it)
            while (bins.size > BINS) bins.removeFirst()
        }
    }

    /** Takes the signal [code] of module 0xA8, from the task [from]; false for one not read. */
    fun take(code: Int, from: Int, b: ByteArray, p: Int, length: Int, at: Long): Boolean {
        when (code) {
            CELLS -> if (length >= 8 + 7 * CELL) cells(b, p, at)
            SENT, GOT -> {
                val n = b.word(p + 12)
                if (length < 16 || n !in 2..MOST_L3 || 16 + n > length) return false
                // The rest have signals of their own.
                if (b.u8(p + 16) and 15 != RR) return true
                val pdu = b.copyOfRange(p + 16, p + 16 + n)
                say(at, RR_MESSAGE, pdu)
                if (code == GOT) told(pdu, at)
            }
            REPORT -> {
                val n = b.word(p + 16)
                if (length < 20 || n !in 5..L2 || 20 + n > length || b.u8(p + 20) != RR || b.u8(p + 21) != 0x15) return false
                val pdu = b.copyOfRange(p + 20, p + 20 + n)
                say(at, RR_MESSAGE, pdu)
                report(pdu, at)
            }
            GRANTS -> if (length >= 20 + L2) {
                val frame = b.word(p + 16).toLong() and 0xFFFFFFFFL
                val pdu = b.copyOfRange(p + 20, p + 20 + L2)
                if (frame == grantedFrame || b.u8(p + 21) != RR) return true
                grantedFrame = frame
                granted(pdu, at)
                // Paging for nobody fills the channel, several times a second.
                if (!(b.u8(p + 22) == 0x21 && b.u8(p + 24) == 1 && b.u8(p + 25) == NOBODY)) say(at, RR_GRANT, pdu)
            }
            ACCESS -> if (length >= 14 && b.u8(p + 12) == 0 && b.u8(p + 13) == 0) {
                val request = b.u8(p + 5)
                asked = at to request
                say(at, RR_ACCESS, byteArrayOf(request.toByte()))
            }
            // TS 44.004 7.2: the layer 1 header of an SACCH block.
            BLOCK_SENT -> if (length >= 18 && b.word(p + 8) == 0 && b.u8(p + 16) <= 31 && b.u8(p + 17) <= MOST_ADVANCE) {
                sacch = Sacch(at, b.u8(p + 16), b.u8(p + 17))
            }
            RADIO_GOT -> {
                val data = (p + 32..p + length - 176 step 176).count { radio(b, it, at) }
                if (data > 0) bin(at).run { slotsDown = maxOf(slotsDown, data) }
            }
            RADIO_SENT -> if (length >= 32) {
                val scheme = b.u8(p + 28)
                val octets = OCTETS.getOrNull(scheme - MCS_1) ?: return true
                val bin = bin(at)
                bin.up[scheme - MCS_1]++
                bin.framesUp.merge(b.word(p + 8).toLong(), 1, Int::plus)
                if (b.word(p + 12) == NEW) bin.rlcUp += octets else bin.upAgain++
            }
            CONTROL_SENT -> if (length >= 28 + L2) say(at, MAC_UP, b.copyOfRange(p + 28, p + 28 + L2))
            LLC_GOT -> if (length >= 16) bin(at).llcDown += b.word(p + 12).takeIf { it in 1..MOST_LLC } ?: 0
            LLC_SENT -> if (length >= 32) bin(at).llcUp += b.word(p + 28).takeIf { it in 1..MOST_LLC } ?: 0
            else -> return false
        }
        return true
    }

    private fun cells(b: ByteArray, p: Int, at: Long) {
        val list = (0 until 7).mapNotNull { i ->
            val o = p + 8 + CELL * i
            val cell = Cell(at, b.u16(o + 2), b.u8(o + 4), b.u8(o + 5), b.i16(o + 6), b.i16(o + 8))
            cell.takeIf { b.u16(o) == 1 && it.arfcn <= 1023 && it.bsic <= 63 && it.rxLev <= 63 && it.c1 in -100..100 && it.c2 in -200..200 }
        }
        if (list.isNotEmpty()) cells = list
    }

    /** One block; whether it is a data block. */
    private fun radio(b: ByteArray, o: Int, at: Long): Boolean {
        val kind = b.word(o + 24)
        val failed = b.word(o + 16)
        if (kind == 0) {
            // A dummy block says nothing, dozens of times a second.
            if (failed == 0 && b.u8(o + 28) shr 6 in 1..2 && b.u8(o + 29) shr 2 != DUMMY) {
                val block = b.copyOfRange(o + 28, o + 28 + L2)
                say(at, MAC_DOWN, block)
                if (block.u8(0) shr 6 == 1 && block.u8(1) shr 2 in ASSIGNING) assigned(block.copyOfRange(1, L2))
            }
            return false
        }
        val octets = OCTETS.getOrNull(kind - MCS_1) ?: return false
        val bin = bin(at)
        bin.down[kind - MCS_1]++
        // MCS-7 to 9 hold two blocks, each with a check of its own.
        bin.rlcDown += when (failed) {
            0 -> octets
            1, 2 -> octets / 2
            else -> 0
        }
        return true
    }

    /** What a packet assignment, a reconfiguration or a power control message says of the channel. */
    private fun assigned(message: ByteArray) {
        val tree = runCatching { RlcMacTree.decode(message, false) }.getOrNull() ?: return
        tree.find("timingAdvanceValue")?.value?.toIntOrNull()?.let { packetAdvance = it }
        val slots = (tree.find("downlinkTimeslotAllocation") ?: tree.find("timeslotAllocation"))?.value ?: return
        val numbers = slots.split(',').mapNotNull { it.trim().toIntOrNull()?.takeIf { slot -> slot in 0..7 } }
        if (numbers.isNotEmpty()) packetSlots = numbers.fold(0) { mask, slot -> mask or (1 shl 7 - slot) }
    }

    /** Channel description (TS 44.018 10.5.2.5) at [i] of [pdu]. */
    private fun channel(pdu: ByteArray, i: Int, at: Long, mode: Int?, codecs: Int? = null): Channel {
        val kind = pdu.u8(i) shr 3
        val second = pdu.u8(i + 1)
        val third = pdu.u8(i + 2)
        val hops = second and 0x10 != 0
        val (type, sub) = when (kind) {
            0, 1, in 16..25 -> 0 to null
            2, 3, 28, 29 -> 1 to (kind and 1)
            in 4..7 -> 2 to (kind and 3)
            in 8..15 -> 3 to (kind and 7)
            else -> null to null
        }
        return Channel(
            at, type, sub, pdu.u8(i) and 7, second shr 5, if (hops) (second and 15 shl 2) or (third shr 6) else null, if (hops) third and 63 else null,
            if (hops) null else (second and 3 shl 8) or third, mode, codecs,
        )
    }

    /** An assignment on the grant channel that answers the phone's own request: a dedicated one, not a packet block. */
    private fun granted(pdu: ByteArray, at: Long) {
        if (pdu.u8(2) != 0x3F || pdu.u8(3) and 0x10 != 0) return
        val (then, request) = asked ?: return
        if (at - then !in 0..GRANT_MS || pdu.u8(7) != request) return
        channel = channel(pdu, 4, at, mode = 0)
        cipher = null
        heard = null
    }

    /** What a message of the network on the dedicated channel changes. */
    private fun told(pdu: ByteArray, at: Long) {
        when (pdu.u8(1)) {
            // Assignment command: the channel, the power, then elements of which the first channel's mode is one.
            0x2E -> if (pdu.size >= 6) channel = channel(pdu, 2, at, mode(pdu, 6) ?: channel?.mode, codecs(pdu, 6))
            // Handover command: the cell, the channel, the reference, the power.
            0x2B -> if (pdu.size >= 9) channel = channel(pdu, 4, at, mode(pdu, 9) ?: channel?.mode, codecs(pdu, 9) ?: channel?.codecs)
            0x35 -> if (pdu.size >= 3) cipher = (pdu.u8(2) shr 1 and 7).takeIf { pdu.u8(2) and 1 == 1 }
            0x0D -> {
                channel = null
                sacch = null
            }
        }
    }

    /** The channel mode element (0x63), one octet. */
    private fun mode(pdu: ByteArray, i: Int): Int? = element(pdu, i, 0x63)?.takeIf { it + 1 < pdu.size }?.let { pdu.u8(it + 1) }

    /** The set of codec modes, bit i for mode i, of a multi-rate configuration (0x03; TS 44.018 10.5.2.21aa) of AMR, its version 1. */
    private fun codecs(pdu: ByteArray, i: Int): Int? = element(pdu, i, 0x03)?.takeIf { it + 3 < pdu.size && pdu.u8(it + 1) >= 2 && pdu.u8(it + 2) shr 5 == 1 }?.let { pdu.u8(it + 3) }

    /** Where the element [wanted] begins among those from [i] on: the lists have their length, the short ones a fixed one. */
    private fun element(pdu: ByteArray, i: Int, wanted: Int): Int? {
        var at = i
        while (at + 1 < pdu.size) {
            if (pdu.u8(at) == wanted) return at
            when (pdu.u8(at)) {
                0x63 -> at += 2
                0x62 -> at += 10
                0x1C, 0x1D, 0x1E, 0x64, 0x66 -> at += if (pdu.u8(at) == 0x64) 4 else 2
                else -> at += if (pdu.u8(at) and 0x80 != 0) 1 else 2 + pdu.u8(at + 1)
            }
        }
        return null
    }

    /** The first octets of measurement results (TS 44.018 10.5.2.20). */
    private fun report(pdu: ByteArray, at: Long) {
        val valid = pdu.u8(3) and 0x40 == 0
        fun of(value: Int) = value.takeIf { valid }
        heard = Heard(at, of(pdu.u8(2) and 63), of(pdu.u8(3) and 63), of(pdu.u8(4) shr 4 and 7), of(pdu.u8(4) shr 1 and 7), pdu.u8(2) and 0x40 != 0)
    }

    /** The cells around the one on [arfcn], strongest first. */
    fun neighbours(at: Long, arfcn: Int): List<Cell> = fresh(at).filter { it.arfcn != arfcn }.sortedByDescending { it.rxLev }

    private fun fresh(at: Long): List<Cell> = cells.filter { it.at in at - CELLS_MS..at + SACCH_MS }

    /** [amr]: the mode speech is sent in, as the physical layer traces it; [got]: the place of the one received in the set of modes. */
    fun gsm(at: Long, amr: Int? = null, got: Int? = null): DiagGsm {
        // The SACCH goes out every 480 ms: without it the channel is gone, whatever the last message was. Only the last of each is kept,
        // and it may be a little newer than the second asked for.
        val near = at - SACCH_MS..at + SACCH_MS
        val sent = sacch?.takeIf { it.at in near }
        val on = channel?.takeIf { sent != null || it.at in near }
        val rx = heard?.takeIf { on != null && it.at in near }
        val dedicated = on?.let {
            GsmDedicatedChannel(
                type = it.type, subchannel = it.sub, timeslot = it.slot, tsc = it.tsc, hopping = it.hsn != null, maio = it.maio, hsn = it.hsn, arfcn = it.arfcn,
                frequencies = null, cipher = cipher, mode = it.mode, dtx = rx?.dtx, txLevel = sent?.level, timingAdvance = sent?.advance, radioLinkCounter = null,
                rxLevFull = rx?.levFull, rxLevSub = rx?.levSub, rxQualFull = rx?.qualFull, rxQualSub = rx?.qualSub,
            )
        }
        val chosen = fresh(at).filter { it.c1 != 0 && it.c2 != 0 }.map { GsmReselection(it.arfcn, it.rxLev, it.c1, it.c2) }
        // AMR on a full rate channel or a half rate one, in the app's numbering of channels ([GsmSpeech]).
        val speech = on?.takeIf { it.mode == 0x41 && it.codecs != null }?.let {
            val down = got?.let { place -> (0..7).filter { mode -> it.codecs!! shr mode and 1 == 1 }.getOrNull(place) }
            GsmSpeech(if (it.type == 1) 12 else 11, down, amr?.takeIf { mode -> it.codecs!! shr mode and 1 == 1 }?.let { mode -> Integer.bitCount(it.codecs!! and (1 shl mode) - 1) }, it.codecs, it.codecs, null)
        }
        return DiagGsm(ci = null, dedicated = dedicated, reselection = chosen, speech = speech, timingAdvance = sent?.advance)
    }

    /** The packet channel over the second before [at], received at [dbm]; null while nothing goes on it. */
    fun gprs(at: Long, dbm: Double): DiagGprs? {
        val now = at / BIN_MS * BIN_MS
        val last = bins.filter { it.at in now - WINDOW_MS until now }
        val down = last.sumOf { it.down.sum() }
        val up = last.sumOf { it.up.sum() }
        if (down == 0 && up == 0 && last.all { it.llcDown == 0 && it.llcUp == 0 }) return null
        fun kbps(octets: Int) = octets * 8 / WINDOW_MS.toDouble()
        fun most(scheme: (Bin) -> IntArray) = (0 until SCHEMES).maxByOrNull { i -> last.sumOf { scheme(it)[i] } }?.plus(NAMED)
        return DiagGprs(
            dlTimeslots = last.maxOfOrNull { it.slotsDown } ?: 0, ulTimeslots = last.maxOfOrNull { it.framesUp.values.maxOrNull() ?: 0 } ?: 0,
            rxDbm = Math.round(dbm).toInt(), txDbm = null, timingAdvance = packetAdvance, dlKbps = kbps(last.sumOf { it.llcDown }), ulKbps = kbps(last.sumOf { it.llcUp }),
            dlBlocks = down.toDouble(), ulBlocks = up.toDouble(), rlcRetx = if (up > 0) 100.0 * last.sumOf { it.upAgain } / up else null, llcRetx = null, llcBler = null,
            ulCodingScheme = if (up > 0) most { it.up } else null, 
            dlTbf = if (down > 0) GprsTbf(null, packetSlots, true, null) else null, ulTbf = if (up > 0) GprsTbf(null, 0, true, null) else null, dlCodingScheme = if (down > 0) most { it.down } else null,
            dlRlcKbps = kbps(last.sumOf { it.rlcDown }), ulRlcKbps = kbps(last.sumOf { it.rlcUp }),
        )
    }

    companion object {
        /** The app's channel numbers of GSM messages ([com.efira.app.modem.mtk.MtkSignal]). */
        private const val RR_MESSAGE = 500
        private const val RR_GRANT = 503
        private const val RR_ACCESS = 504
        private const val MAC_DOWN = 200
        private const val MAC_UP = 201

        private const val SENT = 0x0001
        private const val REPORT = 0x0002
        private const val GOT = 0x0003
        private const val GRANTS = 0x0006
        private const val RADIO_GOT = 0x0007
        private const val CONTROL_SENT = 0x0008
        private const val CELLS = 0x0010
        private const val BLOCK_SENT = 0x015C
        private const val RADIO_SENT = 0x0178
        private const val LLC_SENT = 0x0198
        private const val LLC_GOT = 0x01CE
        private const val ACCESS = 0x020B

        private const val CELL = 14
        private const val RR = 6
        private const val L2 = 23
        private const val MOST_L3 = 251
        private const val MOST_LLC = 1_600
        private const val MOST_ADVANCE = 63
        /** Mobile identity "no identity", in the paging request. */
        private const val NOBODY = 0xF0
        /** Packet Downlink Dummy Control Block (TS 44.060 table 11.2.0.1). */
        private const val DUMMY = 0x25
        /** Packet Downlink Assignment, Power Control/Timing Advance, Timeslot Reconfigure (TS 44.060 table 11.2.0.1). */
        private val ASSIGNING = setOf(0x02, 0x05, 0x07)
        private const val NEW = 5

        private const val MCS_1 = 9
        private const val SCHEMES = 9
        /** MCS-1 in the app's numbering of coding schemes ([DiagGprs]). */
        private const val NAMED = 7
        /** Octets of RLC data a block, by MCS (TS 44.060 table 10.0a.1.1). */
        private val OCTETS = listOf(22, 28, 37, 44, 56, 74, 112, 136, 148)

        private const val WINDOW_MS = 1_000L
        private const val BIN_MS = 100L
        private const val BINS = 30
        private const val GRANT_MS = 5_000L
        private const val SACCH_MS = 2_000L
        private const val CELLS_MS = 10_000L

        private fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF

        private fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)

        private fun ByteArray.i16(at: Int): Int = u16(at).toShort().toInt()

        private fun ByteArray.word(at: Int): Int = u16(at) or (u16(at + 2) shl 16)
    }
}
