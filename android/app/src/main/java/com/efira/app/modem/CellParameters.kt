package com.efira.app.modem

import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.qc.DiagCarrier
import java.util.Locale
import kotlin.math.roundToInt

/** What a cell broadcasts about using it ([CellRules]), in words, with the SIM's own levels against it. Null: not known. */
data class CellParameters(
    /** The weakest RSRP the cell takes, how far the SIM's is above it, and the most a phone may transmit with. */
    val minLevel: String? = null,
    val margin: String? = null,
    val maxPower: String? = null,
    /** The same for RSRQ, only where the cell sets a limit. */
    val minQuality: String? = null,
    val qualityMargin: String? = null,
    val referencePower: String? = null,
    val pathLoss: String? = null,
    /** The RSRP under which an idle phone measures its own channel, and other ones: "< −70" or "Always". */
    val searchOwn: String? = null,
    val searchOthers: String? = null,
    /** Access classes held back. */
    val barring: List<MessageFact> = emptyList(),
    /** The networks that share the cell, "262 / 01 Telekom · primary"; empty for one. */
    val networks: List<String> = emptyList(),
) {
    companion object {
        /** For the primary [cell] of [sim], which its [rules] are of; the networks by [names]. */
        fun of(sim: ResolvedSim, cell: RadioCell, rules: CellRules?, names: PlmnNames?): CellParameters {
            val least = rules?.leastQuality(cell.rat)
            val own = ownPower(sim, cell)
            return CellParameters(
                rules?.minLevel?.let(::dbm), rules?.margin(cell.rsrp)?.let(::db),
                // Without p-Max the phone's own power class is the limit (36.331, 38.331).
                rules?.maxPower?.let(::dbm) ?: "UE max".takeIf { rules?.selection == true },
                least?.let { db(it.toDouble()) }, least?.let { cell.rsrq?.minus(it) }?.let(::db),
                (rules?.referencePower ?: own?.rsPower?.roundToInt())?.let(::dbm), (rules?.pathLoss(cell.rsrp) ?: own?.pathloss)?.let(::db),
                searchText(rules, rules?.searchOwnBelow), searchText(rules, rules?.searchOthersBelow), rules?.barring.orEmpty(),
                rules?.networks?.filterNot(CellNetworks::isReserved)?.takeIf { it.size > 1 }?.let { networkLines(it, rules.networks.first(), names) }.orEmpty(),
            )
        }

        /** Once the SIB is read, a cell without the threshold has the phone always measure. */
        private fun searchText(rules: CellRules?, below: Int?): String? = below?.let { "< $it".replace('-', '−') } ?: "Always".takeIf { rules?.idle == true }

        private fun dbm(value: Int): String = "$value dBm".replace('-', '−')

        private fun db(value: Double): String =
            (if (value % 1.0 == 0.0) value.toLong().toString() else String.format(Locale.US, "%.1f", value)).replace('-', '−') + " dB"
    }
}

/** The least RSRQ where it says something: the lowest code (−34 dB on LTE, −43 dB on NR) lets every level pass. */
internal fun CellRules.leastQuality(rat: Rat): Int? = minQuality?.takeIf { it > if (rat == Rat.NR) -43 else -34 }

/**
 * The LTE [cell]'s carrier where the modem gives its own path loss and reference signal power, for uplink power control:
 * a phone already camped on the cell does not read SIB2 again. Null while the modem's carrier is another cell.
 */
internal fun ownPower(sim: ResolvedSim, cell: RadioCell): DiagCarrier? = if (cell.rat != Rat.LTE) null else
    sim.sim.diag?.carriers?.firstOrNull { it.slot == 0 && it.pathloss != null && it.pci == cell.pci && it.earfcn == cell.arfcn?.toLong() }

/** "262 / 01 Telekom · primary" for each of [networks]; [first] is the one the cell lists first. */
internal fun networkLines(networks: List<String>, first: String, names: PlmnNames?): List<String> = networks.map { network ->
    listOfNotNull(network.replace("-", " / "), CellNetworks.nameOf(network, names)).joinToString(" ") + if (network == first) " · primary" else ""
}
