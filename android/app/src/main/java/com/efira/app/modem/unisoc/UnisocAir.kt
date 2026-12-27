package com.efira.app.modem.unisoc

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * The physical layer's trace points that are read: one for each transport block, channel report and random access.
 *
 * Their numbers are the firmware's own and name nothing, so each is known by what it must obey: a block's size follows from its
 * resource blocks and MCS (TS 38.214 §5.1.3.2, within 3 %; TS 36.213 table 7.1.7.2.1-1), the counts equal the
 * stack's own second by second, a preamble is the one the handover command assigned, its power the target plus the path loss. In
 * another firmware the same numbers may be other points: [agrees] compares what they add up to with the modem's counters, and
 * nothing is shown until it does.
 *
 * Words by point, all u32:
 *  - what a PDSCH is for, before its other points: LTE [2], NR [0] the RNTI. Broadcast, paging and random access responses are left out:
 *    they are not the phone's data, and a repeat of them is no error;
 *  - LTE assignment (one point a carrier): [0] carrier, [1] HARQ process, [2] resource blocks, [4] transmission mode;
 *  - its block, right after: [0] carrier, [2] 1 new, 0 sent again, [3] MCS, [4] bits; with two codewords the second's after it, laid out the same: only where the
 *    phone had told of rank 2, and mostly of the first's size;
 *  - LTE uplink block: [0] carrier, [2] 1 new, 0 again, [4] resource blocks, [7] bits;
 *  - NR block received: [0] carrier, [2] 1 new, 0 again, [4] resource blocks, [5] MCS, [7] code rate ([nrRateUnit]), [8] bits, [10] layers, [11] its low byte bits a symbol;
 *  - NR uplink grant: [8] resource blocks, [11] MCS; and its block: [0] bits;
 *  - NR channel report on PUSCH: [2] bits of part 1, [3] part 1 from the top bit: rank − 1, then 4 bits of CQI (TS 38.212 table 6.3.2.1.2-3);
 *  - LTE power headroom, each subframe: [1] 2 for a PUSCH sent, [2] its resource blocks, [3] headroom, dB, [4] the limit, dBm. The power is the limit less
 *    the headroom, the limit itself below 0 (TS 36.213 5.1.1.1): the headroom falls by 10·log10 of the blocks, and the power is the one traced below;
 *  - LTE transmission: [0] power, 1/16 dBm, [2] headroom, [3] resource blocks;
 *  - NR PUSCH: [0] power, [1] the limit, [4] 10·log10 of the blocks, all in 1/16; under the limit when LTE takes its share. NR PUCCH: [2] power. It begins at
 *    P0 plus the path loss of the preamble (TS 38.213 7.2.1): −114 + 126 = 12 dBm. NR headroom: [1], dB, [3] 10·log10 of the blocks;
 *  - LTE uplink modulation: [1] bits a symbol; the limit is 23 dBm for exactly the QPSK blocks and 22.5 for the others. NR's follows from the block's
 *    size, which only one of the two MCS tables gives (MCS 0 is the same in both);
 *  - 2G speech sent, 50 times a second: [0] the AMR mode, [1] 0 speech, 1 and 2 a silence descriptor, every eighth frame (TS 26.093), 3 nothing.
 *    Received: a u32 with the codec's place in that set in the second octet, the place the network wants of the
 *    phone in the first: what is sent follows it in 22 to 29 ms, and what is received follows the phone's own request in 240 to 260;
 *  - random access: see [Try].
 *
 * The points' clock is a third of a second behind the stack's, the same through a run of the modem.
 */
internal class UnisocAir(private val access: (Try) -> Unit = {}) {
    /** One direction of a carrier over a while. */
    class Sum {
        var blocks = 0
            private set
        /** Sent again after a failure. */
        var again = 0
            private set
        var bits = 0L
            private set
        var newBits = 0L
            private set
        private var grants = 0
        private var rbSum = 0L
        private var mcsSum = 0L
        private var mcsBlocks = 0
        private var layerSum = 0L
        private var layered = 0

        /** Blocks by modulation, received ones only new: QPSK, 16QAM, 64QAM, 256QAM, 1024QAM. */
        val mods = LongArray(5)

        /** The last assignment's transmission mode (LTE). */
        var mode: Int? = null
            private set
        private var powers = 0.0
        private var powered = 0
        private var controls = 0.0
        private var controlled = 0

        /** The last power headroom, dB. */
        var headroom: Int? = null

        /** Of these blocks the second codeword's (LTE with two layers and more), one a grant that had both; null before any. */
        var second: Sum? = null
            private set

        fun second(size: Int, new: Boolean, mcs: Int, bitsPerSymbol: Int?) {
            for (sum in listOf(this, second ?: Sum().also { second = it })) {
                sum.block(size, new)
                if (new && bitsPerSymbol != null) {
                    sum.coded(mcs)
                    sum.modulated(bitsPerSymbol)
                }
            }
        }

        fun power(dbm: Double) {
            powers += dbm
            powered++
        }

        fun control(dbm: Double) {
            controls += dbm
            controlled++
        }

        fun grant(rb: Int, mode: Int? = null) {
            grants++
            rbSum += rb
            if (mode != null) this.mode = mode
        }

        fun block(size: Int, new: Boolean) {
            blocks++
            bits += size
            if (new) newBits += size else again++
        }

        fun coded(mcs: Int) {
            mcsBlocks++
            mcsSum += mcs
        }

        fun modulated(bitsPerSymbol: Int) {
            mods[bitsPerSymbol / 2 - 1]++
        }

        fun layers(n: Int) {
            layered++
            layerSum += n
        }

        operator fun plusAssign(o: Sum) {
            blocks += o.blocks
            again += o.again
            bits += o.bits
            newBits += o.newBits
            grants += o.grants
            rbSum += o.rbSum
            mcsSum += o.mcsSum
            mcsBlocks += o.mcsBlocks
            layerSum += o.layerSum
            layered += o.layered
            for (i in mods.indices) mods[i] += o.mods[i]
            if (o.mode != null) mode = o.mode
            powers += o.powers
            powered += o.powered
            controls += o.controls
            controlled += o.controlled
            if (o.headroom != null) headroom = o.headroom
            o.second?.let { more -> (second ?: Sum().also { second = it }) += more }
        }

        /** The first codeword's part: rate, mean MCS and modulation. */
        val firstMbps: Double get() = mbps - (second?.mbps ?: 0.0)
        val firstMcs: Double? get() = (mcsBlocks - (second?.mcsBlocks ?: 0)).takeIf { it > 0 }?.let { (mcsSum - (second?.mcsSum ?: 0)).toDouble() / it }
        val firstModulation: String? get() = second.let { more -> if (more == null) modulation else most(LongArray(mods.size) { mods[it] - more.mods[it] }) }

        /** Mean transmit power, dBm, on PUSCH and on PUCCH. */
        val power: Double? get() = if (powered > 0) powers / powered else null
        val control: Double? get() = if (controlled > 0) controls / controlled else null
        val rbs: Double? get() = if (grants > 0) rbSum.toDouble() / grants else null
        val mcs: Double? get() = if (mcsBlocks > 0) mcsSum.toDouble() / mcsBlocks else null
        val layers: Double? get() = if (layered > 0) layerSum.toDouble() / layered else null

        /** Blocks sent again, %. */
        val bler: Double? get() = if (blocks > 0) 100.0 * again / blocks else null
        val mbps: Double get() = bits / WINDOW_MS / 1_000.0
        val modulation: String? get() = most(mods)

        private fun most(counts: LongArray): String? = counts.indices.maxByOrNull { counts[it] }?.takeIf { counts[it] > 0 }?.let { NAMES[it] }
        val count: Int get() = grants
    }

    /**
     * One preamble and what came of it, as the points tell it. LTE: the power (1/16 dBm) and the cell's target, then the preamble, then
     * the response's timing advance, the frame and subframe of the preamble, and Msg3's scrambling, which holds the temporary C-RNTI and
     * the PCI. NR: the frame and slot, the path loss with the power, the preamble; then the response's timing advance and temporary
     * C-RNTI, and its own frame and slot.
     */
    class Try(val nr: Boolean, val at: Long) {
        var preamble: Int? = null
        /** 1/16 dBm. */
        var power: Int? = null
        var pathLoss: Int? = null
        var frame: Int? = null
        /** LTE: the subframe, NR: the slot. */
        var slot: Int? = null
        var advance: Int? = null
        var rnti: Int? = null
        var pci: Int? = null
        var answerFrame: Int? = null
        var answerSlot: Int? = null
        /** A block came to the phone's own C-RNTI after the response (NR). */
        var served = false
        internal var scrambling = 0
    }

    class Report(val at: Long, val rank: Int, val cqi: Int)

    private class Bin(val at: Long) {
        val sums = arrayOfNulls<Sum>(WAYS)
    }

    private val bins = ArrayDeque<Bin>()

    /** When the points came last, on their own clock; 0 before any. */
    var last = 0L
        private set

    /** NR's last channel report. */
    var report: Report? = null
        private set

    private var lteTry: Try? = null
    private var nrTry: Try? = null
    private var ltePower = 0
    private var nrPower = 0
    private var nrLoss = 0
    private var nrFrame = -1
    private var nrSlot = -1

    /** The last LTE assignment's carrier and resource blocks: its block follows. */
    private var assigned = -1
    private var assignedRbs = 0

    /** The PDSCH now told of is for the phone's own C-RNTI. */
    private var lteOwn = true
    private var nrOwn = true

    private val scores = IntArray(2)

    /** NR's uplink grants whose blocks have not gone, by HARQ process: resource blocks and MCS; null when gone. */
    private val granted = arrayOfNulls<IntArray>(32)

    /** The AMR mode of the last speech frame sent on 2G, and when. */
    private var amr = -1
    private var amrAt = 0L

    /** The place in the set of codec modes of the last speech frame received, and when. */
    private var amrGot = -1
    private var amrGotAt = 0L

    /** When a PUSCH of one resource block went, which the transmission's trace does not tell from PUCCH. */
    private var single = 0L

    /** A block that came at [at] is next: its points follow ([records]). */
    fun begin(at: Long) {
        if (at < last - RUN_MS) bins.clear()
        last = at
        val start = at / BIN_MS * BIN_MS
        if (bins.lastOrNull()?.at != start) {
            bins.addLast(Bin(start))
            while (bins.size > BINS) bins.removeFirst()
        }
        waiting(at)
    }

    /** Whether the [number] of a grant or block is of [carrier], 0 the PCell: with two SIMs the second's PCell is 2. */
    private fun of(number: Int, carrier: Int) = number == carrier || number == carrier + 2

    private fun sum(way: Int): Sum = bins.last().let { bin -> bin.sums[way] ?: Sum().also { bin.sums[way] = it } }

    private fun point(number: Int, words: Int, b: ByteArray, p: Int, at: Long) {
        fun w(i: Int) = b.word(p + 4 * i)
        when (number) {
            LTE_FOR -> if (words == 5) lteOwn = w(2) in OWN_RNTIS
            LTE_GRANT, LTE_GRANT_2 -> {
                val carrier = if (number == LTE_GRANT) 0 else 1
                assigned = -1
                if (!lteOwn || words != 10 || !of(w(0), carrier) || w(2) !in 1..LTE_RBS) return
                assigned = carrier
                assignedRbs = w(2)
                sum(carrier).grant(w(2), w(4).takeIf { it in 1..10 })
            }
            LTE_BLOCK, LTE_BLOCK_2 -> {
                val carrier = if (number == LTE_BLOCK) 0 else 1
                if (words != 5 || !of(w(0), carrier) || assigned != carrier || w(3) !in 0..31 || w(4) !in 0..MOST_BITS) return
                val new = w(2) == 1
                val sum = sum(carrier)
                sum.block(w(4), new)
                if (new) lteBitsPerSymbol(w(3), assignedRbs, w(4))?.let {
                    sum.coded(w(3))
                    sum.modulated(it)
                }
            }
            LTE_SECOND, LTE_SECOND_2 -> {
                val carrier = if (number == LTE_SECOND) 0 else 1
                // Without bits: a codeword the assignment left out.
                if (words != 5 || !of(w(0), carrier) || assigned != carrier || w(3) !in 0..31 || w(4) !in 1..MOST_BITS) return
                sum(carrier).second(w(4), w(2) == 1, w(3), lteBitsPerSymbol(w(3), assignedRbs, w(4)))
            }
            LTE_SENT -> {
                if (words != 10 || w(0) != 0 || w(2) !in 0..1 || w(4) !in 1..LTE_RBS || w(7) !in 0..MOST_BITS) return
                sum(LTE_UP).apply { grant(w(4)); block(w(7), w(2) == 1) }
            }
            LTE_HEADROOM -> if (words == 6 && w(1) == 2 && w(2) in 1..LTE_RBS && w(3) in -60..60 && w(4) in 10..30) {
                if (w(2) == 1) single = at
                sum(LTE_UP).power((w(4) - maxOf(0, w(3))).toDouble())
            }
            LTE_POWERED -> if (words == 7 && w(3) == 1 && w(2) == 0 && w(0) in POWERS && at - single > SINGLE_MS) sum(LTE_UP).control(w(0) / 16.0)
            NR_POWERED -> if (words == 9 && w(0) in POWERS && w(1) in w(0)..MOST_POWER && w(4) in BLOCKS_DB) sum(NR_UP).power(w(0) / 16.0)
            NR_CONTROL -> if (words == 11 && w(2) in POWERS && w(1) == w(2)) sum(NR_UP).control(w(2) / 16.0)
            NR_HEADROOM -> if (words == 6 && w(1) in -60..60 && w(3) in BLOCKS_DB) sum(NR_UP).headroom = w(1)
            NR_BLOCK -> {
                val rbs = w(4)
                val mcs = w(5)
                val layers = w(10)
                val order = w(11) and 0xFF
                if (!nrOwn || words != 14 || w(0) != 0 || w(2) !in 0..1 || rbs !in 1..NR_RBS || mcs !in 0..31 || layers !in 1..8 || order !in ORDERS || w(8) !in 1..MOST_BITS) return
                // Resource elements a block by the size: 12 subcarriers of 14 symbols at most, less than one is no transport block.
                val each = if (mcs < NR_AGAIN && w(7) > 0) w(8) * nrRateUnit(mcs, w(7)) / w(7) / order / layers / rbs else 1.0
                if (each !in 0.5..RB_ELEMENTS) return
                val new = w(2) == 1
                sum(NR_DOWN).apply {
                    grant(rbs)
                    block(w(8), new)
                    layers(layers)
                    if (new && mcs < NR_AGAIN) {
                        coded(mcs)
                        modulated(order)
                    }
                }
            }
            NR_GRANT -> {
                if (words != 13 || w(8) !in 1..NR_RBS || w(11) !in 0..31) return
                sum(NR_UP).apply { grant(w(8)); if (w(11) < NR_AGAIN) coded(w(11)) }
                if (w(12) in granted.indices) granted[w(12)] = intArrayOf(w(8), w(11))
            }
            NR_SENT -> if (words == 2 && w(0) in 1..MOST_BITS && w(1) in 0..31) {
                sum(NR_UP).block(w(0), true)
                granted[w(1)]?.let { (rbs, mcs) -> nrBitsPerSymbol(mcs, rbs, w(0)) }?.let(sum(NR_UP)::modulated)
                granted[w(1)] = null
            }
            LTE_ORDER -> if (words == 5 && w(1) in ORDERS) sum(LTE_UP).modulated(w(1))
            SPEECH_GOT -> if (words >= 1 && w(0) shr 8 in 0..3 && w(0) and 255 in 0..3) {
                amrGot = w(0) shr 8
                amrGotAt = at
            }
            SPEECH -> if (words >= 2 && w(0) in 0..7 && w(1) in 0..3) {
                amr = w(0)
                amrAt = at
            }
            NR_REPORT -> {
                val bits = w(2)
                if (words != 11 || bits !in 4..6) return
                val said = w(3) ushr (32 - bits)
                // 0: out of range, and what stands there before the first measurement.
                if (said and 15 != 0) report = Report(at, (said shr 4) + 1, said and 15)
            }
            NR_FOR -> if (words == 11) {
                val asked = nrTry
                // A response's RA-RNTI may be any small number: the one of the phone's own preamble is known.
                nrOwn = w(0) in 1..LAST_RNTI && w(0) != asked?.slot?.let { 1 + 14 * it }
                if (nrOwn && asked?.advance != null) {
                    asked.served = true
                    nrEnd()
                }
            }
            LTE_POWER -> if (words == 6) ltePower = w(1)
            LTE_PREAMBLE -> {
                if (words != 4 || w(1) !in 0..63) return
                lteEnd()
                lteTry = Try(false, at).apply { preamble = w(1); power = ltePower.takeIf { it in POWERS } }
            }
            LTE_ADVANCE -> if (words == 2) lteTry?.let { it.advance = (w(0) and 0x7FF).takeIf { ta -> ta <= MOST_ADVANCE } }
            LTE_SENT_AT -> if (words == 1) lteTry?.takeIf { it.advance != null && it.frame == null }?.let {
                if (w(0) and 0xFFFF in 0..1023 && w(0) ushr 16 in 0..9) {
                    it.frame = w(0) and 0xFFFF
                    it.slot = w(0) ushr 16
                }
            }
            LTE_MSG3 -> if (words == 1) lteTry?.takeIf { it.frame != null }?.let {
                if (it.scrambling++ != SCRAMBLING) return
                it.rnti = (w(0) ushr 14 and 0xFFFF).takeIf { rnti -> rnti in 1..LAST_RNTI }
                it.pci = (w(0) and 0x1FF).takeIf { pci -> pci <= 503 }
                lteEnd()
            }
            NR_OCCASION -> if (words == 5 && w(2) in 0..159 && w(3) in 0..1023) {
                nrSlot = w(2)
                nrFrame = w(3)
            }
            NR_POWER -> if (words == 7) {
                nrLoss = w(0)
                nrPower = w(1)
            }
            NR_PREAMBLE -> {
                if (words != 7 || w(4) !in 0..63) return
                nrEnd()
                nrTry = Try(true, at).apply {
                    preamble = w(4)
                    power = nrPower.takeIf { it in POWERS }
                    pathLoss = nrLoss.takeIf { it in 30..200 }
                    if (nrFrame >= 0) {
                        frame = nrFrame
                        slot = nrSlot
                    }
                }
                nrFrame = -1
            }
            NR_ANSWER -> if (words == 3) nrTry?.takeIf { it.advance == null }?.let {
                it.advance = w(0).takeIf { ta -> ta in 0..NR_ADVANCE }
                it.rnti = w(2).takeIf { rnti -> rnti in 1..LAST_RNTI }
            }
            NR_ANSWERED_AT -> if (words == 10) nrTry?.takeIf { it.advance == w(0) && it.answerFrame == null && w(3) in 0..1023 }?.let {
                it.answerFrame = w(3)
                it.answerSlot = w(4)
            }
        }
    }

    /** A preamble left alone: a response comes within 10 ms or not at all, and the first block to the phone within the second. */
    private fun waiting(at: Long) {
        lteTry?.let { if (at - it.at !in 0..ANSWER_MS) lteEnd() }
        nrTry?.let { if (at - it.at !in 0..(if (it.advance == null) ANSWER_MS else SERVED_MS)) nrEnd() }
    }

    private fun lteEnd() {
        lteTry?.let(access)
        lteTry = null
    }

    private fun nrEnd() {
        nrTry?.let(access)
        nrTry = null
    }

    /** The AMR mode 2G speech is sent in; null outside a call. */
    fun speech(at: Long): Int? = amr.takeIf { it >= 0 && amrAt in at - LATE_MS..at + LATE_MS }

    /** The place of the mode 2G speech is received in among those of the set, lowest first; null outside a call. */
    fun speechGot(at: Long): Int? = amrGot.takeIf { it >= 0 && amrGotAt in at - LATE_MS..at + LATE_MS }

    /** The whole second before the newest points, by [LTE_DOWN], [LTE_DOWN_2], [LTE_UP], [NR_DOWN], [NR_UP]; null without points of late before [at]. */
    fun second(at: Long): Array<Sum>? {
        if (last == 0L || last !in at - LATE_MS..at + LATE_MS) return null
        val now = last / BIN_MS * BIN_MS
        val out = Array(WAYS) { Sum() }
        for (bin in bins) if (bin.at in now - WINDOW_MS until now) bin.sums.forEachIndexed { i, sum -> if (sum != null) out[i] += sum }
        return out
    }

    /**
     * Compares the last second's blocks of LTE ([nr] false) or NR with the [bytes] the stack counted in one. The two seconds are not the
     * same, so a figure within two thirds agrees; a rate too low to tell says nothing.
     */
    fun compare(at: Long, nr: Boolean, bytes: Long) {
        if (bytes < TELLING_BYTES) return
        val seen = second(at) ?: return
        val traced = (if (nr) seen[NR_DOWN].newBits else seen[LTE_DOWN].newBits + seen[LTE_DOWN_2].newBits) / 8.0
        val i = if (nr) 1 else 0
        scores[i] = if (traced / bytes in 0.6..1.67) minOf(scores[i] + 1, SURE) else maxOf(scores[i] - 1, -SURE)
    }

    /** Whether the points are the ones known: in [firmware] seen, until the counters contradict, in another once they agree. */
    fun agrees(nr: Boolean, firmware: String?): Boolean {
        val score = scores[if (nr) 1 else 0]
        return score > 0 || score > -SURE && firmware != null && firmware.startsWith(FIRMWARE)
    }

    companion object {
        /** The records of a block that came at [at], from [from] on, each to the trace of its technology's connection; all have begun it. */
        fun records(b: ByteArray, from: Int, at: Long, lte: UnisocAir, nr: UnisocAir, gsm: UnisocAir) {
            var p = from
            while (p + 4 <= b.size) {
                val id = b.word(p)
                var words = id and 15
                p += 4
                if (words == 15) {
                    if (p + 4 > b.size) return
                    words = b.word(p)
                    p += 4
                    if (words < 0 || words > (b.size - p) / 4) return
                }
                if (p + 4 * words > b.size) return
                // Three quarters of a million records a second under load: the table is asked only for numbers in its range.
                val number = id ushr 4
                if (number in FIRST..LAST) {
                    (if (number >= NR_FIRST || number == NR_HEADROOM) nr else if (number ushr 16 == GSM_POINTS) gsm else lte).point(number, words, b, p, at)
                }
                p += 4 * words
            }
        }

        const val LTE_DOWN = 0
        const val LTE_DOWN_2 = 1
        const val LTE_UP = 2
        const val NR_DOWN = 3
        const val NR_UP = 4
        private const val WAYS = 5

        const val WINDOW_MS = 1_000L
        private const val BIN_MS = 100L
        private const val BINS = 14
        /** The points are a third of a second late, and come in bursts. */
        private const val LATE_MS = 2_500L
        private const val RUN_MS = 2_000L
        private const val ANSWER_MS = 100L
        private const val SERVED_MS = 1_000L
        private const val TELLING_BYTES = 30_000L
        private const val SURE = 3
        private const val FIRMWARE = "5G_MODEM_V2_24A"

        private const val FIRST = 0x17021B8
        /** NR's numbers are from here on, but for one; 2G's have these upper digits. */
        private const val NR_FIRST = 0x2000000
        private const val GSM_POINTS = 0x190
        private const val LAST = 0x298012D
        private const val NR_HEADROOM = 0x17021B8
        private const val LTE_ADVANCE = 0x1A00057
        private const val LTE_SENT_AT = 0x1A00064
        private const val LTE_MSG3 = 0x1A00065
        private const val SPEECH = 0x19007A4
        private const val SPEECH_GOT = 0x19003EA
        private const val LTE_ORDER = 0x1980EAE
        private const val LTE_HEADROOM = 0x1A00084
        private const val LTE_POWER = 0x1A0008E
        private const val LTE_SENT = 0x1A00091
        private const val LTE_PREAMBLE = 0x1A00094
        private const val LTE_POWERED = 0x1A8001C
        private const val LTE_FOR = 0x1D00026
        private const val LTE_GRANT = 0x1D003D2
        private const val LTE_BLOCK = 0x1D003D3
        private const val LTE_GRANT_2 = 0x1D003D5
        private const val LTE_BLOCK_2 = 0x1D003D6
        private const val LTE_SECOND = 0x1D003D4
        private const val LTE_SECOND_2 = 0x1D003D7
        private const val NR_ANSWER = 0x20800E7
        private const val NR_FOR = 0x288027B
        private const val NR_GRANT = 0x288030A
        private const val NR_BLOCK = 0x2880363
        private const val NR_OCCASION = 0x290005E
        private const val NR_SENT = 0x290028A
        private const val NR_ANSWERED_AT = 0x29008F6
        private const val NR_PREAMBLE = 0x298001E
        private const val NR_REPORT = 0x29800C1
        private const val NR_CONTROL = 0x2980127
        private const val NR_POWERED = 0x2980128
        private const val NR_POWER = 0x298012D

        /** Msg3's scrambling is the sixth of the eight words traced for it. */
        private const val SCRAMBLING = 5
        private const val LTE_RBS = 110
        private const val NR_RBS = 275
        private const val MOST_BITS = 1_300_000
        private const val NR_AGAIN = 28
        private const val RB_ELEMENTS = 170.0
        private const val MOST_ADVANCE = 1_282
        private const val NR_ADVANCE = 3_846
        private const val LAST_RNTI = 0xFFF2
        /** TS 36.321 table 7.1-1: under it a random access response's. */
        private val OWN_RNTIS = 0x3D..LAST_RNTI
        private const val MOST_POWER = 33 * 16
        private val POWERS = -60 * 16..MOST_POWER
        private const val SINGLE_MS = 8L
        /** 10·log10 of 1 to 273 resource blocks, in 1/16 dB: what a word that is it can hold. */
        private val BLOCKS_DB: Set<Int> = (1..NR_RBS).flatMap { val db = 160 * log10(it.toDouble()); listOf(db.toInt(), Math.round(db).toInt()) }.toSet()
        private val ORDERS = setOf(2, 4, 6, 8, 10)
        private val NAMES = listOf("QPSK", "16QAM", "64QAM", "256QAM", "1024QAM")

        /** Transport block bits on 100 resource blocks by I_TBS (TS 36.213 table 7.1.7.2.1-1): on fewer the size is close to its share. */
        private val BITS_100 = intArrayOf(
            2_792, 3_624, 4_584, 5_736, 7_224, 8_760, 10_296, 12_216, 14_112, 15_840, 17_568, 19_848, 22_920, 25_456, 28_336, 30_576, 32_856,
            36_696, 39_232, 43_816, 46_888, 51_024, 55_056, 57_336, 61_664, 63_776, 75_376, 78_704, 81_176, 84_760, 87_936, 90_816, 93_800, 97_896,
        )

        /** I_TBS by MCS of the table with 256QAM (7.1.7.1-1A). */
        private val WITH_256 = intArrayOf(0, 2, 4, 6, 8, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 27, 28, 29, 30, 31, 32, 33)

        /**
         * Bits a symbol of an LTE block: no point says which of the two MCS tables the carrier has, but the size does, for by one it is
         * half as large again as by the other. Null where neither fits, as for broadcast, whose sizes are a fifth or less of it.
         */
        fun lteBitsPerSymbol(mcs: Int, rbs: Int, bits: Int): Int? {
            if (mcs > 28) return null
            fun off(index: Int) = abs(ln(bits / (BITS_100[index] * rbs / 100.0)))
            val without = off(if (mcs <= 9) mcs else if (mcs <= 16) mcs - 1 else mcs - 2)
            val with = if (mcs <= 27) off(WITH_256[mcs]) else Double.MAX_VALUE
            return when {
                minOf(without, with) > NEAR -> null
                without <= with -> if (mcs <= 9) 2 else if (mcs <= 16) 4 else 6
                else -> if (mcs <= 4) 2 else if (mcs <= 10) 4 else if (mcs <= 19) 6 else 8
            }
        }

        /** Bits a symbol and the code rate by MCS: with 256QAM (TS 38.214 table 5.1.3.1-2) and without (6.1.4.1-1). */
        private val NR_WITH = nrTable("2:120,193,308,449,602;4:378,434,490,553,616,658;6:466,517,567,616,666,719,772,822,873;8:682.5,711,754,797,841,885,916.5,948")
        private val NR_WITHOUT = nrTable("2:120,157,193,251,308,379,449,526,602,679;4:340,378,434,490,553,616,658;6:466,517,567,616,666,719,772,822,873,910,948")

        private fun nrTable(text: String): List<Pair<Int, Double>> =
            text.split(';').flatMap { part -> part.substringAfter(':').split(',').map { part.substringBefore(':').toInt() to it.toDouble() / 1_024 } }

        /** What a code rate is told in: 1/2048 with the MCS table of 256QAM, which has halves of 1/1024, else 1/1024 (a call's blocks, those of DCI 1_0). */
        fun nrRateUnit(mcs: Int, rate: Int): Double = if (NR_WITH.getOrNull(mcs)?.let { (it.second * 2_048).roundToInt() == rate } == true) 2_048.0 else 1_024.0

        /** Bits a symbol of an NR block sent: by the MCS table under which its resource blocks have as many resource elements as a slot leaves them. */
        fun nrBitsPerSymbol(mcs: Int, rbs: Int, bits: Int): Int? {
            fun of(table: List<Pair<Int, Double>>): Int? = table.getOrNull(mcs)?.let { (order, rate) -> order.takeIf { bits / (order * rate * rbs) in SENT_ELEMENTS } }
            val with = of(NR_WITH)
            val without = of(NR_WITHOUT)
            return if (with == null) without else with.takeIf { without == null || without == it }
        }

        /** 9 to 13 symbols of 12 subcarriers. */
        private val SENT_ELEMENTS = 105.0..160.0

        /** On two or three resource blocks a size is up to a third off its share. */
        private const val NEAR = 0.3

        private fun ByteArray.word(at: Int): Int =
            this[at].toInt() and 0xFF or (this[at + 1].toInt() and 0xFF shl 8) or (this[at + 2].toInt() and 0xFF shl 16) or (this[at + 3].toInt() shl 24)
    }
}
