package com.efira.app.modem

import com.efira.app.modem.qc.DiagNrCarrier
import kotlin.math.abs

/**
 * The SINR a phone measured on one CSI-RS resource over a reading's window (Shannon, helper v65): sums in whole dB over
 * [count] measurements, of the best antenna and of each one. The modem names the resource ([resource]:
 * NZP-CSI-RS-ResourceId), its place in its resource set ([index]) and the time ([atMs]: when the record came, ms into 40 ms of
 * the primary cell's frames; null while unknown), but no carrier: RRC configures all three per cell ([CsiPorts.sinrs]).
 */
data class CsiRsSinr(
    val resource: Int, val index: Int, val atMs: Double?, val count: Int, val sum: Int,
    val rxCounts: List<Int> = emptyList(), val rxSums: List<Int> = emptyList(),
) {
    val sinr: Double get() = sum.toDouble() / count

    /** Per antenna; null for one without measurements. */
    val sinrRx: List<Double?>?
        get() = rxCounts.mapIndexed { i, n -> if (n > 0) rxSums[i].toDouble() / n else null }.dropLastWhile { it == null }.ifEmpty { null }

    /** With [other]'s measurements of the same resource. */
    private fun with(other: CsiRsSinr) = copy(
        count = count + other.count, sum = sum + other.sum,
        rxCounts = rxCounts.zip(other.rxCounts, Int::plus), rxSums = rxSums.zip(other.rxSums, Int::plus),
    )

    companion object {
        /** The resource with the highest mean SINR. Resources are beams of the cell, so a mean over them is no beam's SINR. */
        fun best(measured: List<CsiRsSinr>): CsiRsSinr? =
            measured.groupBy { it.resource to it.index }.values.map { it.reduce { a, b -> a.with(b) } }.maxByOrNull { it.sinr }
    }
}

/**
 * A cell's CSI-RS as RRC configured it: each resource's period and offset in slots ([slots]; null for one without: aperiodic),
 * the resource sets' members in order, and the carrier's subcarrier spacing where signalled. [whole]: heard from the cell's
 * first configuration on, so a resource not listed is not configured.
 */
data class CsiRsConfig(val slots: Map<Int, Pair<Int, Int>?>, val sets: List<List<Int>>, val scsKhz: Int?, val whole: Boolean) {
    /** How a measurement goes with a cell's configuration: not at all; by its number, its time not comparable; by its slot too; an aperiodic resource, sent in any slot. */
    enum class Fit { NONE, UNTIMED, IN_SLOT, APERIODIC }

    /**
     * Whether [measured] can be this cell's: the resource is configured, at that place in a set, and its slot is when the
     * record came. The time decides only where it can be compared: [timed], with a period, at a spacing whose
     * delay is known. An aperiodic resource's place is not compared: the modem gives 1 to the only member of a set.
     */
    fun fit(measured: CsiRsSinr, readScsKhz: Int?, timed: Boolean): Fit {
        if (measured.resource !in slots || sets.none { measured.resource in it }) return Fit.NONE
        val (period, offset) = slots[measured.resource] ?: return Fit.APERIODIC
        if (sets.none { it.getOrNull(measured.index) == measured.resource }) return Fit.NONE
        val at = measured.atMs?.takeIf { timed } ?: return Fit.UNTIMED
        val scs = scsKhz ?: readScsKhz ?: return Fit.UNTIMED
        val delay = DELAY_MS[scs] ?: return Fit.UNTIMED
        val slotsAMs = scs / 15
        // The part of the period the 40 ms can tell, in eighths of a millisecond.
        val cycle = gcd(period * 8 / slotsAMs, WINDOW_MS * 8) / 8.0
        val apart = ((at - delay - offset.toDouble() / slotsAMs) % cycle + 1.5 * cycle) % cycle - cycle / 2
        return if (abs(apart) <= APART_MS) Fit.IN_SLOT else Fit.NONE
    }

    private companion object {
        const val WINDOW_MS = 40
        /**
         * From a slot's start to its record, by subcarrier spacing: 2.45–2.84 ms at 15 kHz and 1.37–1.69 ms at 30 kHz on
         * interfaces 7.00, 7.02, 7.03 and 9.00. For other spacings it is not known.
         */
        val DELAY_MS = mapOf(15 to 2.65, 30 to 1.55)
        const val APART_MS = 0.6

        tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}

/**
 * The CSI-SINR of each of [carriers] (the best resource's), in their order, in a reading taken [at]. A measurement counts for
 * a carrier only when, of all NR cells RRC configured over the reading's window, it can be that one's alone
 * ([CsiRsConfig.fit]), and the configuration of every other cell is known whole. Else it is nobody's: null, as for a carrier
 * the phone did not measure. A serving cell is told by its group and index, so a handover's second stays the primary cell's.
 */
fun CsiPorts.sinrs(slot: Int, measured: List<CsiRsSinr>, carriers: List<DiagNrCarrier>, at: Long? = null): List<CsiRsSinr?> {
    val cells = csiRs(slot, at)
    val keys = carriers.map { c -> live(slot, c.pci, c.arfcn, c.pcell != false)?.let { entry -> entry.index?.let { entry.group to it } } }
    // A carrier RRC did not name could own any of them.
    if (keys.any { it == null } || keys.distinct().size < keys.size) return carriers.map { null }
    // In NR-DC the secondary group has frames of its own.
    val dual = cells.keys.any { it.first == 0 } && cells.keys.any { it.first == 1 }
    // By serving cell: its measurements by the configuration they were made with, the newest first.
    val owned = HashMap<Pair<Int, Int>, java.util.TreeMap<Int, MutableList<CsiRsSinr>>>()
    for (m in measured) {
        val fitting = cells.mapNotNull { (cell, configs) ->
            val scs = carriers.getOrNull(keys.indexOf(cell))?.scsKhz
            val fits = configs.map { it.fit(m, scs, timed = !dual || cell.first == 0) }
            // The newest configuration that fits, one by its slot before one with the resource aperiodic.
            val version = listOf(CsiRsConfig.Fit.IN_SLOT, CsiRsConfig.Fit.UNTIMED, CsiRsConfig.Fit.APERIODIC).map(fits::indexOf).firstOrNull { it >= 0 }
            version?.let { Triple(cell, it, fits[it]) }
        }
        // A periodic resource is measured in each of its slots, so what came in one is its cell's, not another's aperiodic one.
        val (cell, version) = fitting.singleOrNull()
            ?: fitting.filter { it.third != CsiRsConfig.Fit.APERIODIC }.singleOrNull()?.takeIf { it.third == CsiRsConfig.Fit.IN_SLOT }
            ?: continue
        if (cells.any { (other, configs) -> other != cell && configs.any { !it.whole } }) continue
        owned.getOrPut(cell) { java.util.TreeMap() }.getOrPut(version) { ArrayList() } += m
    }
    return keys.map { key -> owned[key]?.firstEntry()?.value?.let(CsiRsSinr::best) }
}
