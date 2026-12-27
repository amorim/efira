package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/**
 * What an NB-IoT cell broadcasts of itself (TS 36.331 §6.7), for any modem: how it may be used, its random access, and
 * for a satellite's cell the satellite. Null where its block hasn't come: a modem reads each once and may keep it.
 */
data class NbiotCellInfo(
    /** SIB1-NB: the cell identity, the least RSRP to camp on it (dBm), and whether phones on the ground or NTN ones may. */
    val cellId: Long? = null,
    val leastRsrp: Int? = null,
    val barred: Boolean? = null,
    val barredNtn: Boolean? = null,
    /** SIB2-NB: the reference signal's power (dBm), the first NPRACH's subcarriers and repetitions a preamble. */
    val nrsPower: Int? = null,
    val nprachSubcarriers: Int? = null,
    val nprachRepetitions: Int? = null,
    /** SIB31-NB: the serving satellite. */
    val satellite: ServingSatellite? = null,
)

/** A cell's satellite, from SIB31-NB. */
data class ServingSatellite(
    /** When it was heard, ms: the rest is of that moment. */
    val at: Long,
    /**
     * The cell names a later moment instead, within the next 10.24 s (epochTime), which is not read: hardly anything for a
     * geostationary satellite, but a low one flies up to 75 km in that time, and its Doppler is off by some kHz.
     */
    val later: Boolean,
    /** Null where the cell gives orbital elements instead of a position, which is not read. */
    val orbit: SatelliteOrbit?,
    /** The delay both ways between the satellite and the network's reference point, ms (nta-Common): 0 for the satellite itself. */
    val feederMs: Double?,
    /** How that delay changes, nanoseconds a second (nta-CommonDrift), and what it changes by the square of the seconds. */
    val feederDriftNs: Double?,
    val feederDriftVariationNs: Double?,
    /** The delay both ways from that point on to the ground station, ms (k-Mac): 0 where the point is there. */
    val beyondMs: Int,
    /** How much later the phone's uplink is scheduled, ms (k-Offset). */
    val offsetMs: Int?,
    /** How long the phone may use this position, s (ul-SyncValidityDuration). */
    val validS: Int?,
) {
    /**
     * As of [moment]: a modem reads this once for some minutes, and the satellite moves on. What can't be told any more is
     * null, not what it was. The Earth's gravity alone leaves a geostationary satellite 3 km off after half a day and a low
     * one 4 km after a quarter of an hour; its ground station's delay, whose place nobody tells, holds for less.
     */
    fun asOf(moment: Long): ServingSatellite {
        val passed = (moment - at) / 1_000.0
        if (passed <= 0) return this
        val valid = (validS ?: SHORTEST_VALID_S).toDouble()
        val still = orbit?.kind == "GEO"
        val feeder = passed <= if (still) maxOf(valid, HOUR_S) else valid
        val drift = feederDriftNs ?: 0.0
        val variation = feederDriftVariationNs ?: 0.0
        return copy(
            orbit = orbit?.takeIf { passed <= if (still) HALF_DAY_S else maxOf(valid, QUARTER_S) }?.after(passed),
            feederMs = feederMs?.takeIf { feeder }?.let { it + (drift + variation * passed) * passed / 1e6 },
            feederDriftNs = feederDriftNs?.takeIf { feeder }?.let { it + 2 * variation * passed },
        )
    }

    /** From a phone [distance] metres from the satellite to the ground station and back, ms. */
    fun roundTripMs(distance: Double): Double? = feederMs?.let { 2_000 * distance / SatelliteOrbit.LIGHT_M_S + it + beyondMs }

    /** The way between the satellite and the reference point, metres; null where that is the satellite. */
    val feederM: Double? get() = feederMs?.takeIf { it > 0 }?.let { it / 2_000 * SatelliteOrbit.LIGHT_M_S }

    /** How fast that way grows, m/s. */
    val feederRecedingMs: Double? get() = feederDriftNs?.let { it / 2e9 * SatelliteOrbit.LIGHT_M_S }

    private companion object {
        const val SHORTEST_VALID_S = 5
        const val QUARTER_S = 900.0
        const val HOUR_S = 3_600.0
        const val HALF_DAY_S = 43_200.0
    }
}

/** Tracks [NbiotCellInfo] per SIM slot (0-based) from NB-IoT broadcasts; [on] returns whether a message changed it. */
class NbiotCellTracker(private val decode: (L3Message) -> AsnNode?) {
    private val slots = HashMap<Int, NbiotCellInfo>()

    fun on(message: L3Message): Boolean {
        if (message.layer != L3Layer.LTE_RRC || message.channel != "BCCH-DL-SCH-NB") return false
        val tree = decode(message) ?: return false
        val slot = message.sim - 1
        val before = slots[slot] ?: NbiotCellInfo()
        val after = if (message.name == SIB1) sib1(tree, before) else blocks(tree, before, message.at)
        if (after == before) return false
        slots[slot] = after
        return true
    }

    fun snapshot(): Map<Int, NbiotCellInfo> = HashMap(slots)

    /** Another cell's SIB1 drops what the last one's other blocks told. */
    private fun sib1(tree: AsnNode, before: NbiotCellInfo): NbiotCellInfo {
        val cellId = tree.find("cellIdentity-r13")?.value?.let(::bits)
        return (if (cellId == before.cellId) before else NbiotCellInfo(cellId)).copy(
            // Q-RxLevMin counts in 2 dB.
            leastRsrp = tree.number("q-RxLevMin-r13")?.toInt()?.let { it * 2 },
            barred = tree.find("cellBarred-r13")?.value?.let { it == "barred" },
            barredNtn = tree.find("cellBarred-NTN-r17")?.value?.let { it == "barred" },
        )
    }

    private fun blocks(tree: AsnNode, before: NbiotCellInfo, at: Long): NbiotCellInfo {
        var out = before
        tree.find("sib2-r13")?.let { sib2 ->
            out = out.copy(
                nrsPower = sib2.number("nrs-Power-r13")?.toInt(),
                nprachSubcarriers = sib2.counted("nprach-NumSubcarriers-r13"),
                nprachRepetitions = sib2.counted("numRepetitionsPerPreambleAttempt-r13"),
            )
        }
        tree.find("servingSatelliteInfo-r17")?.let { told ->
            val orbit = SatelliteOrbit.ofStateVectors(
                listOf("X", "Y", "Z").mapNotNull { told.number("position$it-r17") },
                listOf("X", "Y", "Z").mapNotNull { told.number("velocityV$it-r17") },
            )
            // What a cell leaves out is 0. An anonymous copy of a log has a 0 too, but no place beside it.
            val common = (told.number("nta-Common-r17") ?: 0).takeIf { it > 0 || orbit != null }
            out = out.copy(
                satellite = ServingSatellite(
                    at = at,
                    later = told.find("epochTime-r17") != null,
                    orbit = orbit,
                    feederMs = common?.let { it * NTA_STEP_MS },
                    feederDriftNs = common?.let { (told.number("nta-CommonDrift-r17") ?: 0) * NTA_DRIFT_STEP_NS },
                    feederDriftVariationNs = common?.let { (told.number("nta-CommonDriftVariation-r17") ?: 0) * NTA_DRIFT_VARIATION_STEP_NS },
                    beyondMs = told.number("k-Mac-r17")?.toInt() ?: 0,
                    offsetMs = told.number("k-Offset-r17")?.toInt(),
                    validS = told.counted("ul-SyncValidityDuration-r17"),
                ),
            )
        }
        return out
    }

    private fun AsnNode.number(name: String): Long? = find(name)?.value?.toLongOrNull()

    /** The number in a name of the schema's: "n48", "s240". */
    private fun AsnNode.counted(name: String): Int? = find(name)?.value?.dropWhile { !it.isDigit() }?.toIntOrNull()

    /** A bit string as the tree writes it: '0101'B. */
    private fun bits(text: String): Long? = text.removePrefix("'").removeSuffix("'B").toLongOrNull(2)

    companion object {
        private const val SIB1 = "System Information Block Type 1-NB"

        /** nta-Common's step: 32.55208 ns. */
        private const val NTA_STEP_MS = 32.55208e-6

        /** nta-CommonDrift's step: 0.2 ns a second. */
        private const val NTA_DRIFT_STEP_NS = 0.2

        /** nta-CommonDriftVariation's step: 0.02 ns a second squared. */
        private const val NTA_DRIFT_VARIATION_STEP_NS = 0.02

        /**
         * Of one cell's [messages] (BCCH-DL-SCH-NB, in order), those that tell what the last of them left known: its
         * first and last SIB1 and the last of each other block read here. A satellite's comes anew every few minutes.
         */
        fun telling(messages: List<L3Message>, decode: (L3Message) -> AsnNode?): List<L3Message> {
            fun cell(message: L3Message) = decode(message)?.find("cellIdentity-r13")?.value
            // Of one moment there may be another cell's before it: its blocks go with it.
            val here = messages.lastOrNull { it.name == SIB1 }?.let(::cell)
            val own = messages.drop(messages.indexOfLast { it.name == SIB1 && cell(it) != here } + 1).dropWhile { it.name != SIB1 }
            val (ones, others) = own.partition { it.name == SIB1 }
            val missing = mutableSetOf("sib2-r13", "servingSatelliteInfo-r17")
            val blocks = others.asReversed().filter { message ->
                if (missing.isEmpty()) return@filter false
                val tree = decode(message) ?: return@filter false
                missing.removeAll { tree.find(it) != null }
            }
            val told = listOfNotNull(ones.firstOrNull(), ones.lastOrNull()) + blocks
            return own.filter { it in told }
        }
    }
}
