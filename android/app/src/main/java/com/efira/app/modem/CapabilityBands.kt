package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.CapabilityCombos
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/**
 * Bands the network asked about in the last RRC UE Capability Enquiry and bands the phone reported in the last UE
 * Capability Information, per technology (LTE or NR).
 *
 * Requested: empty when the network asked without naming bands (no filter); null when no enquiry was seen. Reported:
 * null when no capability was seen. Combined: the bands named in the phone's combination lists, which are fewer than the
 * reported ones where the network filtered them or a band is switched off in the modem: [comboLte] in LTE CA, [comboNr]
 * in NR CA, [comboEndcLte] and [comboEndcNr] in EN-DC. The lists hold single carriers too. Null when that RAT's
 * capability was not seen, empty when it lists no combination. [nrMaxPower]: the phone's maximum output power by
 * reported NR band, dBm, from its power class (TS 38.101-1 table 6.2.1-1): 23 for class 3, the default without
 * ue-PowerClass; 26 for pc2; 29 for pc1dot5. Other classes are left out.
 */
data class CapabilityBands(
    val requestedLte: List<Int>? = null,
    val requestedNr: List<Int>? = null,
    val reportedLte: List<Int>? = null,
    val reportedNr: List<Int>? = null,
    val nrMaxPower: Map<Int, Double>? = null,
    val comboLte: List<Int>? = null,
    val comboNr: List<Int>? = null,
    val comboEndcLte: List<Int>? = null,
    val comboEndcNr: List<Int>? = null,
)

/**
 * Extracts [CapabilityBands] from passing signalling.
 *
 * - Enquiry, LTE RRC: requestedFrequencyBands-r11 for LTE; requestedFreqBandsNR-MRDC-r15 and
 * requestedCapabilityNR-r15's   frequencyBandListFilter (FreqBandList: LTE and NR bands) for EN-DC and NR. NR RRC: each
 * technology's   capabilityRequestFilter (frequencyBandListFilter, or a whole LTE enquiry for eutra). A technology the
 * enquiry asks   about takes its bands from it (none = no filter); others keep their value unless the enquiry still
 * names bands of   them (an LTE band in the EN-DC list). - Information: UE-EUTRA-Capability's supportedBandListEUTRA,
 * with bands above 64 from the -v9e0 list beside it (where   the main entry says 64); UE-NR-Capability's
 * supportedBandListNR. Phones report all LTE bands regardless of the   filter; for NR an Exynos 5400 honours it and
 * an X52 does not.
 */
class CapabilityBandsTracker(private val decode: (L3Message) -> AsnNode?) {
    private val sims = HashMap<Int, CapabilityBands>()

    /** True when [message] changed what is known. */
    @Synchronized
    fun on(message: L3Message): Boolean {
        if (message.layer != L3Layer.LTE_RRC && message.layer != L3Layer.NR_RRC) return false
        val enquiry = message.uplink != true && message.name == "UE Capability Enquiry"
        if (!enquiry && !CapabilityCombos.isCapability(message)) return false
        val tree = decode(message) ?: return false
        val slot = message.sim - 1
        val before = sims[slot] ?: CapabilityBands()
        val after = if (enquiry) requested(before, tree) else reported(before, tree)
        if (after == before) return false
        sims[slot] = after
        return true
    }

    @Synchronized
    fun snapshot(): Map<Int, CapabilityBands> = HashMap(sims)

    private fun requested(before: CapabilityBands, tree: AsnNode): CapabilityBands {
        val rats = HashSet<String>()
        val lte = LinkedHashSet<Int>()
        val nr = LinkedHashSet<Int>()
        fun walk(node: AsnNode) {
            when {
                node.name == "rat-Type" -> node.value?.let { rats += it }
                // LTE: the requested RATs, one element each.
                node.name == "ue-CapabilityRequest" -> node.children.forEach { it.value?.let { rat -> rats += rat } }
                node.name.startsWith("requestedFrequencyBands") -> node.children.forEach { it.value?.toIntOrNull()?.let { band -> lte += band } }
                node.name == "bandInformationEUTRA" -> node.child("bandEUTRA")?.value?.toIntOrNull()?.let { lte += it }
                node.name == "bandInformationNR" -> node.child("bandNR")?.value?.toIntOrNull()?.let { nr += it }
            }
            node.children.forEach(::walk)
        }
        walk(tree)
        return before.copy(
            requestedLte = if ("eutra" in rats || lte.isNotEmpty()) lte.sorted() else before.requestedLte,
            requestedNr = if ("nr" in rats || "eutra-nr" in rats || nr.isNotEmpty()) nr.sorted() else before.requestedNr,
        )
    }

    private fun reported(before: CapabilityBands, tree: AsnNode): CapabilityBands {
        var lte = before.reportedLte
        var nr = before.reportedNr
        var power = before.nrMaxPower
        for ((rat, container) in CapabilityCombos.containers(tree)) when (rat) {
            "eutra" -> container.child("rf-Parameters")?.child("supportedBandListEUTRA")?.let { list ->
                val above64 = container.find("supportedBandListEUTRA-v9e0")?.children
                lte = list.children.mapIndexedNotNull { i, band ->
                    above64?.getOrNull(i)?.child("bandEUTRA-v9e0")?.value?.toIntOrNull() ?: band.child("bandEUTRA")?.value?.toIntOrNull()
                }.distinct().sorted()
            }
            "nr" -> container.child("rf-Parameters")?.child("supportedBandListNR")?.let { list ->
                nr = list.children.mapNotNull { it.child("bandNR")?.value?.toIntOrNull() }.distinct().sorted()
                power = list.children.mapNotNull { band -> band.child("bandNR")?.value?.toIntOrNull()?.let { it to maxPower(band) } }
                    .groupBy({ it.first }, { it.second }).mapNotNull { (band, powers) -> powers.filterNotNull().maxOrNull()?.let { band to it } }.toMap()
            }
        }
        return combined(before.copy(reportedLte = lte, reportedNr = nr, nrMaxPower = power), tree)
    }

    /** [bands] with the combinations of [tree]'s containers; a RAT it lacks keeps its earlier answer. */
    private fun combined(bands: CapabilityBands, tree: AsnNode): CapabilityBands =
        CapabilityCombos.containers(tree).fold(bands) { known, (rat, container) ->
            val (lte, nr) = CapabilityCombos.combinedBands(rat, container) ?: return@fold known
            when (rat) {
                "eutra" -> known.copy(comboLte = lte)
                "nr" -> known.copy(comboNr = nr)
                else -> known.copy(comboEndcLte = lte, comboEndcNr = nr)
            }
        }

    /** A BandNR's maximum output power by its power class, dBm; null for a class other than 1.5, 2 and 3. */
    private fun maxPower(band: AsnNode): Double? = when {
        band.child("ue-PowerClass-v1610")?.value == "pc1dot5" -> 29.0
        else -> when (band.child("ue-PowerClass")?.value) {
            null, "pc3" -> 23.0
            "pc2" -> 26.0
            else -> null
        }
    }

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }
}
