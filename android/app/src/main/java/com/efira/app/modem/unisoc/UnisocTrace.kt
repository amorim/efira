package com.efira.app.modem.unisoc

import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.QcLogRaw
import java.util.Locale
import java.util.TreeMap
import java.util.function.LongConsumer

/**
 * The cells and the signalling in the log a UNISOC modem writes: SMP frames, as its log node gives them and the phone's
 * modem log files hold them (all little-endian).
 *
 * A frame of channel 0, type 0 is a block: [u32 number][u16 length][u8 0xF8][u8 stream], [u32 0][u32 ticks a
 * second: 1000][u32 tick, ms since the modem started][12 bytes 0], then records. Stream 0xFF is the protocol stack's, 0xF5 the
 * physical layer's trace points. A record is [u32 id] and as many u32 words as the id's low 4 bits say, 15: as the next
 * word says. id >> 4:
 *  - 0x20: a signal between the stack's tasks: a 56-byte head (u8 from and to at 14 and 15, u8 module at 16, u16 code at 18, u16
 *    body length at 22, u32 tick at 44), the body, and with some a message after it: [u16 0x28][u16 length][bytes];
 *  - 0x16: a piece of a longer record: [u32 its id >> 4][u32 number][u32 whole length][u32 offset][bytes];
 *  - 0x03: a print: [u32 arguments in bits 0–4, words of the format in 5–15], the format, the arguments;
 *  - 0x28: an IP packet: [u32 where][u32 bytes logged][u32 bytes of the packet][u32 tick][packet]. Where: 8 from the modem's own
 *    IMS stack, 9 to it, whole and after IPsec; 1 and 2, all the phone's traffic up and down, cut to 60 bytes;
 *  - the rest: trace points, whose texts only the firmware's maker has. Of the physical layer's a few are read ([UnisocAir]).
 *
 * The RRC messages have a signal for each logical channel, NAS one for each message type, SIP one each way, in the clear. The
 * measurements and the cells' names are in signals of their own.
 *
 * Two SIMs: each has its own tasks in the stack ([SIM_TASKS]), so a signal's head tells whose it is.
 * What both share is told below ([shared]). In another firmware the tasks may be others: there
 * all is of the SIM a print named last.
 *
 * What a SIM's signals say is read by [UnisocSim]. Those not read are counted in [unread].
 */
class UnisocTrace(private val decoder: MessageDecoder? = null, private val message: (QcLogRaw) -> Unit = {}) {
    /** From the log's version text: "5G_MODEM_V2_24A_W25.35.2_P9" and "UMS9632". */
    var firmware: String? = null
        private set
    var chip: String? = null
        private set

    var blocks = 0L
        private set
    var records = 0L
        private set

    /** Blocks missing by their streams' numbers, and blocks whose records do not add up to their length. */
    var lost = 0L
        private set
    var torn = 0L
        private set

    /** Signals not read, by module << 16 | code. */
    val unread = TreeMap<Int, Int>()

    private var clockTick = 0L
    private var clockMs = 0L
    private val numbers = HashMap<Int, Pair<Long, Long>>()
    private val pieces = LinkedHashMap<Int, Piece>()

    private class Piece(val whole: ByteArray) {
        var have = 0
    }

    /**
     * A file's head: the modem's [tick] was at [ms] since 1970, and the times of the blocks after it follow from that. The
     * modem renews that tick once a second while the time beside it is exact, so a head puts the blocks up to a second
     * late, never early: of a boot's heads the earliest is taken. One 5 s or more away is of another boot, or of a clock set anew.
     */
    fun clock(tick: Long, ms: Long) {
        val known = clockMs + (tick - clockTick).toInt()
        clockMs = if (ms - known in 0 until SAME_BOOT_MS) known else ms
        clockTick = tick
        // Another file's blocks: their numbers need not go on from the last one's.
        numbers.clear()
    }

    /**
     * Live: what comes from here on was made by [now]. A block later than that says the clock is ahead by the difference, and
     * the clock goes back: a level from the future would be in no reading. [Long.MAX_VALUE] for a file read later.
     */
    fun arrived(now: Long) {
        limit = now
    }

    private var limit = Long.MAX_VALUE

    /** When the modem's [tick] was, ms since 1970. */
    private fun time(tick: Long): Long {
        val at = clockMs + (tick - clockTick).toInt()
        if (at <= limit) return at
        clockMs -= at - limit
        return limit
    }

    /** How far the log has come: live it comes in bursts, and what is newer has not come yet. */
    internal var written = 0L
        private set

    /** The streams' blocks, and the records in them, are a little out of order; further back is another run of the modem. */
    private fun wrote(at: Long) {
        if (at > written || written - at > 2_000) written = at
    }

    /**
     * A frame's payload. [before] hears the time of each signal before it is taken, so that a reading of a moment
     * passed is made of what came by then.
     */
    fun frame(channel: Int, type: Int, b: ByteArray, before: LongConsumer) {
        if (channel == VERSION_CHANNEL && type == VERSION_TYPE) return version(b)
        // The block's own shape is the check: another firmware generation may put blocks on another frame channel.
        if (!isBlock(b)) return
        blocks++
        val stream = b.u8(7)
        val number = b.u32(0)
        val at = time(b.u32(BLOCK_TICK))
        wrote(at)
        // Numbers go on while the log is off: between a recording's old blocks and its own none is lost.
        numbers.put(stream, number to at)?.let { (last, then) -> if (number > last + 1 && at - then < 2_000) lost += number - last - 1 }
        if (stream != STACK) {
            if (stream == PHYSICAL) traced(b, at)
            return
        }
        var p = BLOCK_HEAD
        while (p + 4 <= b.size) {
            val id = b.u32(p)
            var words = (id and 15).toInt()
            var data = p + 4
            if (words == 15) {
                if (data + 4 > b.size) break
                val said = b.u32(data)
                if (said > (b.size - data) / 4) break
                words = said.toInt()
                data += 4
            }
            val end = data + 4 * words
            if (end > b.size) break
            records++
            record((id shr 4).toInt(), b, p, data, end, at, before)
            p = end
        }
        if (p != b.size) torn++
    }

    private fun record(kind: Int, b: ByteArray, from: Int, data: Int, end: Int, at: Long, before: LongConsumer) {
        when (kind) {
            SIGNAL -> signal(b, data, end, at, before)
            PIECE -> {
                if (end - data < 16 || b.u32(data) != SIGNAL.toLong()) return
                val number = b.u32(data + 4).toInt()
                val whole = b.u32(data + 8)
                val offset = b.u32(data + 12)
                if (whole !in 8..MAX_RECORD) return
                if (offset == 0L) {
                    pieces.remove(number)
                    if (pieces.size >= MAX_PIECES) pieces.remove(pieces.keys.first())
                    pieces[number] = Piece(ByteArray(whole.toInt()))
                }
                val piece = pieces[number] ?: return
                if (piece.have.toLong() != offset || piece.whole.size.toLong() != whole) {
                    pieces.remove(number)
                    return
                }
                val n = minOf(end - data - 16, piece.whole.size - piece.have)
                b.copyInto(piece.whole, piece.have, data + 16, data + 16 + n)
                piece.have += n
                if (piece.have < piece.whole.size) return
                pieces.remove(number)
                val head = if (piece.whole.u32(0) and 15 == 15L) 8 else 4
                signal(piece.whole, head, piece.whole.size, at, before)
            }
            PRINT -> if (named != null) printed(b, data, end)
            PACKET -> packet(b, data, end, at, before)
        }
    }

    /** The version text: lines of "name: value". */
    private fun version(b: ByteArray) {
        if (b.size <= TAG) return
        val lines = String(b, TAG, b.size - TAG, Charsets.ISO_8859_1).lineSequence().map { it.trim() }.toList()
        fun value(name: String) = lines.firstOrNull { it.startsWith(name) }?.substringAfter(':', "")?.trim()?.ifEmpty { null }
        firmware = value("BASE") ?: value("Platform") ?: firmware
        chip = value("HW")?.substringBefore('_')?.uppercase(Locale.ROOT)?.ifEmpty { null } ?: chip
    }

    // ── Signals ───────────────────────────────────────────────────────────

    private fun signal(b: ByteArray, from: Int, end: Int, block: Long, before: LongConsumer) {
        if (end - from < SIGNAL_HEAD) return
        val key = b.u8(from + 16) shl 16 or b.u16(from + 18)
        val length = b.u16(from + 22)
        val body = from + SIGNAL_HEAD
        if (body + length > end) return
        // A block's tick is its first record's: a signal has its own.
        val own = clockMs + (b.u32(from + 44) - clockTick).toInt()
        val at = if (own in block - 2_000..block + 2_000) time(b.u32(from + 44)) else block
        before.accept(at)
        for (sim in sims) sim.settle(at)
        name(at, 100)
        val source = b.u8(from + 14)
        val to = b.u8(from + 15)
        val owner = tasksSim(source, to)
        // Layer 1 gives 2G's blocks to a task of both SIMs, which passes each on to its SIM's stack.
        if (tasked && owner == null && to == GSM_SHARED && (key == UnisocSim.GSM_BROADCAST || key == GSM_GRANTS)) return
        val sim = owner ?: shared(key, b, body, length)
        if (owner == null && !tasked && key == UnisocSim.LTE_EVENT && length >= UnisocSim.EVENT_HEAD && b.u32(body + 8) == 3_001L) {
            name(at, 0)
            named = at to b.copyOfRange(body, body + length)
            return
        }
        if (!sim.take(key, source, b, body, length, end, at)) {
            unread[key] = (unread[key] ?: 0) + 1
            return
        }
        when (key) {
            UnisocSim.LTE_REPORT, LTE_REQUEST -> lteOn = sim.also { it.connectedAt = at }
            UnisocSim.NR_SCHEDULING, UnisocSim.NR_LAYERS, NR_REQUEST -> nrOn = sim.also { it.connectedAt = at }
            else -> if (owner != null && key shr 16 == UnisocSim.GSM) gsmOn = sim
        }
    }

    // ── The SIMs ─────────────────────────────────────────────────────────

    private var messages = 0L

    internal fun next(): Long = ++messages

    private val sims = arrayOf(UnisocSim(0, this, decoder, message), UnisocSim(1, this, decoder, message))

    /** Where no task names the SIM: the one a print named last, and whether one did. */
    private var current = sims[0]
    private var printedOnce = false

    /** A task of one SIM was seen: the table is this firmware's. */
    private var tasked = false

    /**
     * Whose the physical layer's points and the stack's shared signals are, by technology: the SIM that told of a connection last. A radio serves
     * one connection of a technology at a time; the points are a third of a second late, but so are they in the file.
     */
    private var lteOn = sims[0]
    private var nrOn = sims[0]
    private var gsmOn = sims[0]
    private var callOn: UnisocSim? = null

    /** Whether the SIM beside [sim] has a connection at [at]: its physical layer told of one within the last reports. */
    internal fun busyBeside(sim: UnisocSim, at: Long): Boolean = sims.any { it !== sim && at - it.connectedAt in 0..BUSY_MS }

    /** [sim] was given an NR leg. */
    internal fun onNr(sim: UnisocSim) {
        nrOn = sim
    }

    /** [sim]'s SIP agreed on a codec. */
    internal fun onCall(sim: UnisocSim) {
        callOn = sim
    }

    /** The SIM of a signal between the tasks [from] and [to]; null where they are shared. */
    private fun tasksSim(from: Int, to: Int): UnisocSim? {
        if (firmware?.startsWith(FIRMWARE) == false) return null
        val number = maxOf(SIM_TASKS[from].toInt(), SIM_TASKS[to].toInt())
        if (number == 0) return null
        tasked = true
        return sims[number - 1]
    }

    /** The SIM of the signal [key] between shared tasks, whose body is at [p]. */
    private fun shared(key: Int, b: ByteArray, p: Int, length: Int): UnisocSim = when {
        !tasked -> current
        key == UnisocSim.LTE_EVENT || key == UnisocSim.LTE_LAYERS || key == UnisocSim.LTE_ACCESS -> lteOn
        key == UnisocSim.NR_EVENT -> nrOn
        // "[0]INVITE".
        key == UnisocSim.SIP_SENT || key == UnisocSim.SIP_GOT ->
            if (length > 7 && b.u8(p + 4) == '['.code && b.u8(p + 6) == ']'.code) sims.getOrNull(b.u8(p + 5) - '0'.code) ?: current else current
        key shr 16 == UnisocSim.GSM -> gsmOn
        else -> current
    }

    /** The physical layer's points, each to the SIM connected on its technology. */
    private fun traced(b: ByteArray, at: Long) {
        for (sim in sims) sim.air.begin(at)
        val lte = if (tasked) lteOn.air else current.air
        val nr = if (tasked) nrOn.air else current.air
        val gsm = if (tasked) gsmOn.air else current.air
        UnisocAir.records(b, BLOCK_HEAD, at, lte, nr, gsm)
    }

    /** A name of an LTE cell that no task gives a SIM: it waits for the print right after it, which has the SIM's number. */
    private var named: Pair<Long, ByteArray>? = null

    /** The print after such an event: "… card_id=%d , eventid=%d ", its first argument the SIM, from 0. */
    private fun printed(b: ByteArray, data: Int, end: Int) {
        if (end - data < 4) return
        val info = b.u32(data).toInt()
        val args = data + 4 + 4 * (info ushr 5 and 0x7FF)
        if (info and 31 != 2 || args + 8 > end || b.u32(args + 4) != 3_001L) return
        if (!String(b, data + 4, args - data - 4, Charsets.ISO_8859_1).contains("card_id=%d , eventid=%d")) return
        val card = b.u32(args)
        if (card > 1) return
        if (current.slot != card.toInt()) {
            // What came before the first name was taken as the first SIM's.
            if (!printedOnce) sims.reverse().also { sims.forEachIndexed { slot, sim -> sim.slot = slot } } else current = sims[card.toInt()]
        }
        printedOnce = true
        named?.let { name(it.first, 0) }
    }

    /** The name waiting for its SIM is the last SIM's, once it waited [wait] ms by [now]. */
    private fun name(now: Long, wait: Long) {
        val (at, body) = named ?: return
        if (now - at < wait) return
        named = null
        current.take(UnisocSim.LTE_EVENT, 0, body, 0, body.size, body.size, at)
    }

    /** An IP packet of the IMS stack: of the SIM whose SIP agreed on a codec last. */
    private fun packet(b: ByteArray, data: Int, end: Int, at: Long, before: LongConsumer) {
        if (end - data < PACKET_HEAD + 20) return
        val up = when (b.u32(data)) {
            IMS_SENT -> true
            IMS_GOT -> false
            else -> return
        }
        val ip = data + PACKET_HEAD
        val stop = minOf(end, ip + minOf(b.u32(data + 4), Int.MAX_VALUE / 2L).toInt())
        val udp = when (b.u8(ip) shr 4) {
            6 -> (ip + 40).takeIf { stop > ip + 40 && b.u8(ip + 6) == UDP }
            // Not a fragment: only the first has the UDP header.
            4 -> (ip + 4 * (b.u8(ip) and 15)).takeIf { b.u8(ip + 9) == UDP && b.be16(ip + 6) and 0x3FFF == 0 }
            else -> null
        } ?: return
        if (udp + 8 > stop) return
        val tick = b.u32(data + 12)
        val own = clockMs + (tick - clockTick).toInt()
        val then = if (own in at - 2_000..at + 2_000) time(tick) else at
        before.accept(then)
        wrote(then)
        (callOn ?: current).packet(up, b, udp + 8, stop, b.be16(udp + 4) - 8, then, tick)
    }

    /** The cells of each SIM at [at] (ms since 1970); null when none was measured a few seconds before. */
    fun reading(at: Long): Reading.Cells? {
        name(at, 100)
        val lines = LinkedHashMap<Int, String>()
        val read = sims.mapNotNull { it.reading(at, lines) }
        return if (read.isEmpty()) null else Reading.Cells(RadioSnapshot(SourceKind.UNISOC, at, read), stats = lines)
    }

    companion object {
        private const val VERSION_CHANNEL = 1
        private const val VERSION_TYPE = 0x9D
        private const val TAG = 8
        private const val BLOCK_TICK = 16
        private const val BLOCK_HEAD = 32
        private const val STACK = 0xFF
        private const val PHYSICAL = 0xF5
        private const val SIGNAL = 0x20
        private const val PIECE = 0x16
        private const val PRINT = 0x03
        private const val PACKET = 0x28
        private const val MAX_RECORD = 1L shl 20
        private const val MAX_PIECES = 8
        private const val PACKET_HEAD = 16
        private const val IMS_SENT = 8L
        private const val IMS_GOT = 9L
        private const val UDP = 17
        private const val SAME_BOOT_MS = 5_000L
        private const val SIGNAL_HEAD = UnisocSim.SIGNAL_HEAD

        /** The firmware the tasks are known of. */
        private const val FIRMWARE = "5G_MODEM_V2_24A"

        /** The SIM, from 1, by the number of a task that serves one alone: RRC, NAS, measurements, the SIM card, 2G's stack. A SIM's second is the next number. */
        private val SIM_TASKS = ByteArray(256).also { tasks ->
            for (first in intArrayOf(0x09, 0x0B, 0x23, 0x2C, 0x2F, 0x4E, 0x95, 0x9B, 0xD2, 0xD6, 0xD8)) {
                tasks[first] = 1
                tasks[first + 1] = 2
            }
        }
        /** NR's report comes every 2 s, LTE's every 60 ms. */
        private const val BUSY_MS = 3_000L
        private const val GSM_SHARED = 0x5D
        private const val GSM_GRANTS = 0xA80006

        /** RRC's messages on the common channel up: a connection asked for. */
        private const val LTE_REQUEST = 0xFC0007
        private const val NR_REQUEST = 0xF90006

        /** Whether [b], a frame's payload of channel 0, is a block of records. */
        fun isBlock(b: ByteArray): Boolean = isBlock(b, 0, b.size)

        private fun isBlock(b: ByteArray, from: Int, size: Int): Boolean =
            size >= BLOCK_HEAD && b.u8(from + 6) == 0xF8 && b.u16(from + 4) == size && b.u32(from + 12) == 1_000L

        /**
         * The tick of the protocol stack's block in the SMP frame at [from], [length] bytes long; −1 for any other frame (the physical
         * layer's blocks come apart from the stack's, up to half a second behind).
         */
        fun tick(b: ByteArray, from: Int, length: Int): Long {
            if (length < SMP_HEAD + BLOCK_HEAD || from + length > b.size) return -1
            if (b.u8(from + 6) != 0 || b.u8(from + 7) != 0 || !isBlock(b, from + SMP_HEAD, length - SMP_HEAD) || b.u8(from + SMP_HEAD + 7) != STACK) return -1
            return b.u32(from + SMP_HEAD + BLOCK_TICK)
        }

        /**
         * Whether the SMP frame at [from], [length] bytes long, is a block of the physical layer's trace points: nine tenths of the log,
         * which only its maker's tools read.
         */
        fun isTrace(b: ByteArray, from: Int, length: Int): Boolean =
            length >= SMP_HEAD + BLOCK_HEAD && from + length <= b.size && b.u8(from + 6) == 0 && b.u8(from + 7) == 0 &&
                isBlock(b, from + SMP_HEAD, length - SMP_HEAD) && b.u8(from + SMP_HEAD + 7) != STACK

        /** Whether the SMP frame [b] is the modem's answer to the version query. */
        fun isVersion(b: ByteArray): Boolean = b.size > SMP_HEAD && b.u8(6) == VERSION_CHANNEL && b.u8(7) == VERSION_TYPE

        private const val SMP_HEAD = 12
    }
}

private fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF

private fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)

private fun ByteArray.i16(at: Int): Int = u16(at).toShort().toInt()

/** Big-endian, as in an IP packet. */
private fun ByteArray.be16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)

private fun ByteArray.u32(at: Int): Long = (u16(at).toLong() or (u16(at + 2).toLong() shl 16))
