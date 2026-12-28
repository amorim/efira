package com.efira.app.modem

import android.content.Context
import com.efira.app.core.NrCellIdFormat
import com.efira.app.modem.asn1.AsnNode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A network's gNB ID length inferred from its NCIs: [bits] of 36, based on [gnbs] distinct gNBs. */
class GnbGuess(val bits: Int, val gnbs: Int) {
    /** Enough gNBs that a wrong guess has at most a 1-in-64 chance. */
    val sure: Boolean get() = gnbs >= NciSplit.ENOUGH_GNBS
}

/** What is known of a network's gNB ID length: broadcast by its cells and inferred from its NCIs. */
class GnbLengthInfo(
    /** gNB-ID-Length-r17 from a cell's SIB1 (Rel-17); authoritative but rarely sent. */
    val broadcast: Int?,
    val guess: GnbGuess?,
    /** Number of distinct NCIs seen for the network. */
    val ncis: Int,
)

/**
 * An NR cell identity (NCI, 36 bits) holds the gNB ID in its top 22–32 bits and the cell's number below (TS 38.300
 * §8.2). The split is the operator's choice and the phone is not told: SIB1 carries the whole NCI, and the optional
 * gNB-ID-Length-r17 (Rel-17) is rarely filled. So it is known beforehand for some networks ([GnbLengths.known]) and
 * otherwise inferred from the NCIs ([guess]), unless a cell broadcasts it.
 */
object NciSplit {
    const val NCI_BITS = 36
    val LENGTHS = 22..32

    /** Default split, 24 + 12 bits, when the network's own is unknown. */
    const val DEFAULT = 24

    /** Minimum distinct gNBs for a sure guess (see [guess]). */
    const val ENOUGH_GNBS = 6

    private const val MAX_NCI = (1L shl NCI_BITS) - 1

    fun gnb(nci: Long, bits: Int): Long = nci ushr (NCI_BITS - bits)

    fun cell(nci: Long, bits: Int): Long = nci and ((1L shl (NCI_BITS - bits)) - 1)

    /** The NCI as [format] writes it, split at [bits] if the format splits. */
    fun format(nci: Long, format: NrCellIdFormat, bits: Int): String {
        fun write(value: Long) = if (format.hex) value.toString(16).uppercase() else value.toString()
        return if (format.split) "${write(gnb(nci, bits))} / ${write(cell(nci, bits))}" else write(nci)
    }

    /**
     * The gNB ID length suggested by one network's NCIs; null when they show none. Cell numbers are small, so the bits
     * between them and the gNB ID are zero in every NCI, while the gNB's lowest bit is set in about half. The highest
     * of the 14 lowest bits that no NCI sets is therefore the top of the cell field. It is taken only when the bit
     * below is clear too (one clear bit may be a gap in cell numbers: 211, 212, 221, 222 leave bit 5 clear), and is
     * [GnbGuess.sure] with [ENOUGH_GNBS] or more gNBs: were that bit the gNB's lowest, all of them would have it clear,
     * a 1-in-2ⁿ chance.
     *
     * Nothing is guessed when the cell numbers use the cell field's top bits (no gap), however many gNBs there are.
     */
    fun guess(ncis: Collection<Long>): GnbGuess? {
        val distinct = ncis.filter { it in 1..MAX_NCI }.toSet()
        if (distinct.size < 2) return null
        val seen = distinct.fold(0L) { all, nci -> all or nci }
        val maxCellBits = NCI_BITS - LENGTHS.first
        val top = (maxCellBits - 1 downTo 0).firstOrNull { seen and (1L shl it) == 0L } ?: return null
        // The cell field is bits 0..top; at least 4 bits (a 32-bit gNB).
        val cellBits = top + 1
        if (cellBits < NCI_BITS - LENGTHS.last || seen and (1L shl (top - 1)) != 0L) return null
        val gnbs = distinct.map { it ushr cellBits }.toSet().size
        return GnbGuess(NCI_BITS - cellBits, gnbs)
    }

    /**
     * Per network named in an NR SIB1: the NCI and, if set (Rel-17), the gNB ID length. From `plmn-IdentityInfoList`,
     * one entry per group of networks sharing an identity.
     */
    fun ofSib1(tree: AsnNode): List<Sib1Identity> {
        val list = tree.find("plmn-IdentityInfoList") ?: return emptyList()
        var country: String? = null
        return list.children.flatMap { entry ->
            val nci = entry.children.firstOrNull { it.name == "cellIdentity" }?.value?.let(::bitString36)
            val length = entry.children.firstOrNull { it.name == "gNB-ID-Length-r17" }?.value?.toIntOrNull()?.takeIf { it in LENGTHS }
            val plmns = entry.children.firstOrNull { it.name == "plmn-IdentityList" }?.children.orEmpty()
            plmns.mapNotNull { plmn ->
                // A network without an MCC has that of the one before it (38.331, PLMN-Identity).
                val mcc = plmn.children.firstOrNull { it.name == "mcc" }?.children?.joinToString("") { it.value.orEmpty() }?.ifEmpty { null } ?: country
                country = mcc
                val mnc = plmn.children.firstOrNull { it.name == "mnc" }?.children?.joinToString("") { it.value.orEmpty() }
                if (mcc.isNullOrEmpty() || mnc.isNullOrEmpty()) null else Sib1Identity(mcc, mnc, nci, length)
            }
        }
    }

    /** Parses the decoder's "0056300de0 (36 bits)" (hex, bits left-aligned) as a number. */
    private fun bitString36(value: String): Long? {
        val hex = value.substringBefore(' ')
        if (!value.endsWith("($NCI_BITS bits)") || hex.length != 10) return null
        return hex.toLongOrNull(16)?.ushr(40 - NCI_BITS)
    }
}

class Sib1Identity(val mcc: String, val mnc: String, val nci: Long?, val gnbLength: Int?)

/**
 * Learns each network's gNB ID length from serving-cell NCIs (readings, SIB1) and broadcast lengths, kept across runs
 * in preferences `gnb_lengths`. NCIs from replayed logs count too. With the lengths [known] beforehand they split NCIs
 * when no length is set ([bits]).
 */
class GnbLengths(context: Context) {
    private val prefs = context.getSharedPreferences("gnb_lengths", Context.MODE_PRIVATE)
    private val ncis = HashMap<String, LinkedHashSet<Long>>()
    private val broadcast = HashMap<String, Int>()
    private val flow = MutableStateFlow<Map<String, GnbLengthInfo>>(emptyMap())

    /** PLMN ("262-02") → what is known of its gNB ID length. */
    val state: StateFlow<Map<String, GnbLengthInfo>> = flow

    init {
        for ((key, value) in prefs.all) {
            when {
                key.startsWith(NCIS) -> (value as? String)?.split(',')?.mapNotNull { it.toLongOrNull(16) }?.let { ncis[key.removePrefix(NCIS)] = LinkedHashSet(it) }
                key.startsWith(BROADCAST) -> (value as? Int)?.let { broadcast[key.removePrefix(BROADCAST)] = it }
            }
        }
        flow.value = (ncis.keys + broadcast.keys).associateWith(::info)
    }

    /** Records an NCI of the network's cell. */
    @Synchronized
    fun see(mcc: String?, mnc: String?, nci: Long) {
        val plmn = key(mcc, mnc) ?: return
        if (nci <= 0 || nci >= 1L shl NciSplit.NCI_BITS) return
        val known = ncis.getOrPut(plmn) { LinkedHashSet() }
        if (!known.add(nci)) return
        if (known.size > KEPT) known.remove(known.first())
        prefs.edit().putString(NCIS + plmn, known.joinToString(",") { it.toString(16) }).apply()
        publish(plmn)
    }

    /** Records a length broadcast by the network's cell. */
    @Synchronized
    fun broadcast(mcc: String?, mnc: String?, bits: Int) {
        val plmn = key(mcc, mnc) ?: return
        if (bits !in NciSplit.LENGTHS || broadcast.put(plmn, bits) == bits) return
        prefs.edit().putInt(BROADCAST + plmn, bits).apply()
        publish(plmn)
    }

    /** Records a SIB1's NCI and, if given, the length, for each network it names. */
    fun onSib1(tree: AsnNode) {
        for (identity in NciSplit.ofSib1(tree)) {
            identity.nci?.let { see(identity.mcc, identity.mnc, it) }
            identity.gnbLength?.let { broadcast(identity.mcc, identity.mnc, it) }
        }
    }

    /** Forgets everything learned, for all networks. */
    @Synchronized
    fun clear() {
        ncis.clear()
        broadcast.clear()
        prefs.edit().clear().apply()
        flow.value = emptyMap()
    }

    private fun info(plmn: String): GnbLengthInfo {
        val known = ncis[plmn].orEmpty()
        return GnbLengthInfo(broadcast[plmn], NciSplit.guess(known), known.size)
    }

    private fun publish(plmn: String) {
        flow.value = flow.value + (plmn to info(plmn))
    }

    companion object {
        private const val NCIS = "n:"
        private const val BROADCAST = "b:"

        /** Newest NCIs kept per network: plenty for the guess, little to store. */
        private const val KEPT = 400

        /**
         * Lengths of networks where many cells agree on one, by [FileCellIndex.networkOf]. The efira.app viewer's page and the
         * desktop viewer have the same lists: GNB_LENGTHS and GNB_LIKELY in view.js, Identity.gnbLengths and gnbLikely in
         * Identities.swift.
         */
        private val KNOWN: Map<Int, Int> = byNetwork(
            22 to intArrayOf(
                208_001, 208_002, 208_008, 208_009, 208_010, 208_011, 208_014, 208_015, 208_016, 208_020, 228_003, 230_001,
                230_002, 230_003, 232_005, 234_015, 234_030, 262_002, 262_003, 262_023, 268_001, 268_003, 268_006, 311_480,
                424_002, 440_010, 440_054, 454_012, 505_003, 520_003, 647_003,
            ),
            24 to intArrayOf(228_002, 310_260, 505_002),
            26 to intArrayOf(310_410, 724_006, 724_010, 724_011, 724_023),
            28 to intArrayOf(234_020, 262_001, 505_001, 520_004),
        )

        /** Lengths of networks nobody has confirmed: better than the default, not than a sure guess. */
        private val LIKELY: Map<Int, Int> = byNetwork(
            22 to intArrayOf(
                202_001, 202_002, 202_003, 204_004, 204_008, 204_016, 208_029, 208_091, 214_003, 214_007, 216_001, 216_030,
                222_001, 228_001, 232_001, 232_003, 232_010, 234_010, 238_001, 244_003, 244_004, 244_005, 244_007, 244_008,
                244_009, 244_012, 244_014, 244_021, 244_033, 244_035, 244_036, 244_091, 248_001, 248_002, 248_003, 248_004,
                248_005, 248_016, 302_131, 302_610, 302_720, 440_011, 440_020, 440_051, 520_005, 520_018, 525_003, 525_005,
                525_010,
            ),
            24 to intArrayOf(
                222_088, 222_099, 313_340, 405_840, 405_854, 405_855, 405_856, 405_857, 405_858, 405_859, 405_860, 405_861,
                405_862, 405_863, 405_864, 405_865, 405_866, 405_867, 405_868, 405_869, 405_870, 405_871, 405_872, 405_873,
                405_874,
            ),
            26 to intArrayOf(313_100),
            28 to intArrayOf(260_006, 724_002, 724_003),
        )

        private fun byNetwork(vararg lengths: Pair<Int, IntArray>): Map<Int, Int> =
            lengths.flatMap { (bits, networks) -> networks.map { it to bits } }.toMap()

        fun key(mcc: String?, mnc: String?): String? = if (mcc.isNullOrEmpty() || mnc.isNullOrEmpty()) null else "$mcc-$mnc"

        /** The network's length known beforehand; null for most. */
        fun known(mcc: String?, mnc: String?): Int? = FileCellIndex.networkOf(mcc, mnc)?.let(KNOWN::get)

        /** The network's length by an unconfirmed list; null for most. */
        fun likely(mcc: String?, mnc: String?): Int? = FileCellIndex.networkOf(mcc, mnc)?.let(LIKELY::get)

        /** The length to split the network's NCIs at, from what is [learned] ([state]). */
        fun bits(mcc: String?, mnc: String?, learned: Map<String, GnbLengthInfo>): Int {
            val info = key(mcc, mnc)?.let(learned::get)
            return bits(mcc, mnc, info?.broadcast, info?.guess)
        }

        /**
         * The length to split the network's NCIs at: the [broadcast] one, the [known] one, a sure [guess], the [likely] one, else
         * [NciSplit.DEFAULT]. A guess comes after the known one: cells of one town can make it wrong.
         */
        fun bits(mcc: String?, mnc: String?, broadcast: Int?, guess: GnbGuess?): Int =
            broadcast ?: known(mcc, mnc) ?: guess?.takeIf { it.sure }?.bits ?: likely(mcc, mnc) ?: NciSplit.DEFAULT
    }
}
