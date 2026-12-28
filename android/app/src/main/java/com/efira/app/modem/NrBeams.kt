package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode

/**
 * The SSB beams an NR cell sends (ssb-PositionsInBurst): bit i of [mask] is SSB index i, out of [slots] places (4, 8 or
 * 64 by frequency).
 */
data class SsbBeams(val mask: Long, val slots: Int) {
    val count: Int get() = java.lang.Long.bitCount(mask)

    operator fun contains(index: Int): Boolean = index in 0..63 && mask ushr index and 1L == 1L

    companion object {
        /**
         * From RRC's [positions]: a dedicated configuration's bitmap, whose length is the number of places, or SIB1's
         * inOneGroup, repeated over groupPresence in FR2. SIB1's eight bits do not tell four places from eight: [tdd]
         * takes eight, which only shows places no beam is sent in.
         */
        internal fun of(positions: AsnNode?, tdd: Boolean): SsbBeams? {
            fun field(name: String): Pair<Long, Int>? = positions?.children?.firstOrNull { it.name == name }?.value?.let(::bitmap)
            for (name in listOf("shortBitmap", "mediumBitmap", "longBitmap")) field(name)?.let { (mask, bits) -> return SsbBeams(mask, bits).takeIf { mask != 0L } }
            val (group, _) = field("inOneGroup") ?: return null
            if (group == 0L) return null
            val present = field("groupPresence")?.first ?: return SsbBeams(group, if (tdd || group > 0xF) 8 else 4)
            var mask = 0L
            for (at in 0 until 8) if (present ushr at and 1L == 1L) mask = mask or (group shl 8 * at)
            return SsbBeams(mask, 64).takeIf { mask != 0L }
        }

        /** "'0100'B" or "0f00 (16 bits)" with its first bit as bit 0, and its length. */
        private fun bitmap(value: String): Pair<Long, Int>? {
            val bits = if (value.startsWith("'")) value.substringAfter('\'').substringBefore('\'')
            else value.substringBefore(' ').map { (it.digitToIntOrNull(16) ?: return null).toString(2).padStart(4, '0') }.joinToString("")
            if (bits.isEmpty() || bits.length > 64 || bits.any { it != '0' && it != '1' }) return null
            var mask = 0L
            bits.forEachIndexed { at, bit -> if (bit == '1') mask = mask or (1L shl at) }
            return mask to bits.length
        }
    }
}

/**
 * The antenna panel a Type I single-panel codebook describes: [n1] × [n2] cross-polarised pairs. Its beams form a grid of
 * [columns] × [rows]: four per pair each way, a single row for one pair (38.214 table 5.2.2.2.1-2).
 */
data class NrPanel(val n1: Int, val n2: Int) {
    val ports: Int get() = 2 * n1 * n2
    val columns: Int get() = n1 * STEPS
    val rows: Int get() = if (n2 > 1) n2 * STEPS else 1

    companion object {
        /** O1, and O2 where there are rows: beams per antenna pair. */
        const val STEPS = 4
    }
}

/**
 * A CSI report the network configured for a carrier: its reportConfigId, the ports it is measured on, the panel (null for
 * two ports, which leave no beam to choose, and for a codebook not read here) and the CSI-RS beams the phone picks from.
 */
data class NrCsiReport(val id: Int, val ports: Int, val panel: NrPanel?, val beams: Int?)

/**
 * What RRC says of a carrier's beams: its CSI [reports] and [srs], the antenna switching of its sounding ("1T4R", or
 * [SRS_OFF] where it is configured without).
 */
data class NrBeamSetup(val reports: List<NrCsiReport>, val srs: String?) {
    /**
     * The report [pmi] was sent for. Where the modem names none, the network's reports must agree on the panel; the
     * CSI-RS beams then only if they agree too.
     */
    fun reportOf(pmi: NrPmi?): NrCsiReport? {
        pmi?.report?.let { id -> reports.filter { it.id == id }.distinct().singleOrNull()?.let { return it } }
        val first = reports.firstOrNull() ?: return null
        if (reports.any { it.ports != first.ports || it.panel != first.panel }) return null
        return first.copy(beams = first.beams.takeIf { beams -> reports.all { it.beams == beams } })
    }

    companion object {
        const val SRS_OFF = "Off"
    }
}

/**
 * The precoder the phone asked for in its last CSI report of a carrier (38.214 5.2.2.2.1). The cell need not follow it.
 */
data class NrPmi(
    val rank: Int,
    /** The CSI-RS resource chosen, by its place in the report's set. */
    val cri: Int?,
    /** The report's reportConfigId; null where the modem names none. */
    val report: Int?,
    val i2: Int,
    /** i1,1, i1,2 and i1,3; or one number, the three packed as they are sent (X1), i1,1 highest. */
    val i1: List<Int>,
    /** How many bits the source has for i1,1, where fewer than a large panel needs. */
    val i11Bits: Int? = null,
) {
    /**
     * The precoder on [panel]'s grid; null where the numbers do not fit it (the report is another panel's). The packed
     * widths are 38.212 table 6.3.1.1.2-1's, codebookMode 1.
     */
    fun on(panel: NrPanel): NrPrecoder? {
        // From 16 ports on, ranks 3 and 4 use beams of half the panel: half as many columns, each two wide.
        val halved = panel.ports >= 16 && rank in 3..4
        val columns = if (halved) panel.columns / 2 else panel.columns
        val bits11 = bitsFor(columns)
        val bits12 = if (rank >= 7 && (panel.n1 == 4 && panel.n2 == 1 || panel.n1 > 2 && panel.n2 == 2)) bitsFor(panel.rows / 2) else bitsFor(panel.rows)
        val bits13 = when {
            rank == 1 || rank > 4 -> 0
            panel.ports == 4 -> if (rank == 2) 1 else 0
            else -> 2
        }
        if (i11Bits != null && i11Bits < bits11) return null
        val parts = when (i1.size) {
            1 -> {
                val x1 = i1[0]
                if (x1 < 0 || x1 ushr (bits11 + bits12 + bits13) != 0) return null
                listOf(x1 ushr (bits12 + bits13), x1 ushr bits13 and (1 shl bits12) - 1, x1 and (1 shl bits13) - 1)
            }
            3 -> i1
            else -> return null
        }
        val (i11, i12, i13) = parts
        if (i11 !in 0 until columns || i12 !in 0 until panel.rows || i13 !in 0 until (1 shl bits13)) return null
        val offset = if (halved) null else secondBeam(panel, rank, i13)
        val column = if (halved) i11 * 2 else i11
        return NrPrecoder(
            i11, i12, i13, i2, column, i12, if (halved) 2 else 1,
            offset?.let { (right, up) -> (column + right) % panel.columns to (i12 + up) % panel.rows },
        )
    }

    private companion object {
        fun bitsFor(values: Int): Int = if (values <= 1) 0 else 32 - Integer.numberOfLeadingZeros(values - 1)

        /**
         * How far the layers' second beam is from the first, columns and rows; null when all layers share one. 38.214
         * tables 5.2.2.2.1-3 (rank 2) and -4 (ranks 3 and 4 below 16 ports). Ranks 5 to 8 use fixed ones, left out.
         */
        fun secondBeam(panel: NrPanel, rank: Int, i13: Int): Pair<Int, Int>? {
            val o = NrPanel.STEPS
            val (n1, n2) = panel
            return when (rank) {
                2 -> when {
                    i13 == 0 -> null
                    n2 == 1 -> i13 * o to 0
                    n1 == n2 -> listOf(o to 0, 0 to o, o to o)[i13 - 1]
                    else -> listOf(o to 0, 0 to o, 2 * o to 0)[i13 - 1]
                }
                3, 4 -> when {
                    n2 == 1 -> (i13 + 1) * o to 0
                    n1 == 3 -> listOf(o to 0, 0 to o, o to o, 2 * o to 0)[i13]
                    else -> listOf(o to 0, 0 to o, o to o).getOrNull(i13)
                }
                else -> null
            }
        }
    }
}

/**
 * A precoder read against its panel: its numbers, its beam's [column] and [row] on the grid with the columns it spans
 * ([width]), and where some layers use another beam, that one's column and row.
 */
data class NrPrecoder(val i11: Int, val i12: Int, val i13: Int, val i2: Int, val column: Int, val row: Int, val width: Int, val second: Pair<Int, Int>?)

/** A carrier's [NrPmi] in the history, with the cell it was sent for. */
data class NrPmiOf(val pci: Int, val arfcn: Long, val pmi: NrPmi)
