package com.efira.app.modem.asn1

import com.efira.app.modem.qc.CaCombo
import com.efira.app.modem.qc.ComboBand
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.Qam1024Limit

/**
 * Band combinations a phone reported in its UE Capability Information (RRC, LTE or NR), read from the decoded tree
 * ([MessageDecoder] opens each capability container in place). Modem-independent, since it is the message itself. Only
 * what the phone sent: the network asks about some bands, and the phone lists combinations of those.
 *
 * - LTE CA, UE-EUTRA-Capability: supportedBandCombination-r10 (bands above 64 in the -v1090 list beside it),
 *   supportedBandCombinationAdd-r11, supportedBandCombinationReduced-r13. A band's MIMO applies to each of its
 *   carriers: supportedMIMO-CapabilityDL (absent: two layers), four where fourLayerTM3-TM4 says so; per carrier in
 *   intraBandContiguousCC-InfoList-r13 where given. Uplink: supportedMIMO-CapabilityUL (absent: one layer).
 * - NR CA (UE-NR-Capability) and EN-DC (UE-MRDC-Capability): supportedBandCombinationList (and the
 *   -UplinkTxSwitch-r16 one, whose combinations transmit on one band at a time: [CaCombo.ulSwitched]). Each points to
 *   a FeatureSetCombination: per band a list of feature sets, the k-th of every band forming one variant of the
 *   combination. Each variant becomes its own combination (duplicates once; a band whose set has neither DL nor UL is
 *   left out of it). NR feature sets are UE-NR-Capability's featureSets (per carrier: maxNumberMIMO-LayersPDSCH,
 *   absent = one layer; UL the larger of codebook and non-codebook PUSCH layers); LTE ones are EN-DC
 *   UE-EUTRA-Capability's featureSetsEUTRA-r15 (per-carrier ids count from 0). A band without a UL feature set has no
 *   uplink.
 * - NR DL modulation, CA and EN-DC alike: 1024-QAM where supportedBandListNR gives the band pdsch-1024QAM-FR1-r17, or
 *   pdsch-1024QAM-2MIMO-FR1-r17 for its carriers of up to two layers (TS 38.306 4.1.2: the better of 1024-QAM on two
 *   and 256-QAM on all); else 256-QAM. supportedModulationOrderDL in feature sets tops out at qam256 and is the same
 *   for every band, so it is not read. A DL feature set's scalingFactor-1024QAM-FR1-r17 (featureSetsDownlink-v1700)
 *   is the band's rate factor on 1024-QAM.
 * - A network may ask for each RAT in a separate enquiry: then the EN-DC answer's feature sets are in the nr and eutra
 *   answers, which [of] takes from the rest of the exchange ([CapabilityExchange]).
 * - LTE DL modulation: 1024-QAM where the band carries dl-1024QAM-r15 within the combination — LTE CA in the -v1530
 *   lists beside supportedBandCombination-r10, -Add-r11 and -Reduced-r13 (same order, a band list per combination),
 *   EN-DC in featureSetsDL-v1550 beside featureSetsDL-r15. The limit across carriers (TS 36.306 4.3.5.31): scaling
 *   factor and weighted layers from RF-Parameters-v1570, an EN-DC combination's own weighted layers from
 *   supportedBandCombinationList-v1570 where given.
 */
object CapabilityCombos {
    class Overview(
        val lte: List<CaCombo>?,
        val endc: List<CaCombo>?,
        val nrca: List<CaCombo>?,
        /** Containers in the message, as "NR Rel-16", "LTE Rel-15", "EN-DC". */
        val containers: List<String>,
        /** Bands the network asked about (requestedBands-r11, appliedFreqBandListFilter). */
        val requestedLte: List<Int>,
        val requestedNr: List<Int>,
        /** Highest LTE categories the phone reports. */
        val categoryDl: Int?,
        val categoryUl: Int?,
        /** NR bands with DL 1024-QAM (pdsch-1024QAM-FR1-r17), and those with it on up to two layers (-2MIMO-). */
        val qam1024: List<Int> = emptyList(),
        val qam1024TwoLayers: List<Int> = emptyList(),
        /** LTE bands with DL 1024-QAM in at least one combination (dl-1024QAM-r15). */
        val qam1024Lte: List<Int> = emptyList(),
        /** The message's own containers by RAT ("eutra", "nr", "eutra-nr"), in its order. */
        val rats: List<String> = emptyList(),
        /** Other answers of the exchange whose containers the lists also use, nearest first. */
        val joined: List<Joined> = emptyList(),
        /** Every band the phone names, alone ([bandsAlone]). */
        val bands: List<CaCombo> = emptyList(),
    ) {
        /** Whether it lists any combination of carriers; a phone without CA has only [bands]. */
        val combined: Boolean get() = !lte.isNullOrEmpty() || !endc.isNullOrEmpty() || !nrca.isNullOrEmpty()

        val empty: Boolean get() = !combined && bands.isEmpty()
    }

    /**
     * Another UE Capability Information of the exchange ([CapabilityExchange]). Its tree is decoded only when the
     * RATs it names ([CapabilityExchange.rats]) include one still missing.
     */
    class Answer(val message: L3Message, decode: () -> AsnNode?) {
        val tree: AsnNode? by lazy(LazyThreadSafetyMode.NONE, decode)
    }

    /**
     * Containers taken from another answer: its [message], their RATs ("nr") and names as in [Overview.containers]
     * ("NR Rel-17").
     */
    class Joined(val message: L3Message, val rats: List<String>, val names: List<String>)

    /** True for the phone's UE Capability Information, the only message with an overview. */
    fun isCapability(message: L3Message): Boolean = message.uplink != false && message.name == "UE Capability Information"

    /**
     * Overview of a decoded UE Capability Information; null if the tree has no capability container. A RAT the message
     * lacks is taken from the nearest of [others] that has it ([CapabilityExchange]) with the same band filter
     * (appliedFreqBandListFilter; an eutra container has none and is taken as it is): EN-DC's feature sets are in the
     * nr and eutra containers, and the lists of every container taken are shown.
     */
    fun of(tree: AsnNode, others: List<Answer> = emptyList()): Overview? {
        val own = ArrayList<Pair<String, AsnNode>>()
        collect(tree, own)
        if (own.isEmpty()) return null
        val containers = ArrayList(own)
        val joined = ArrayList<Joined>()
        var filter = own.firstNotNullOfOrNull { bandFilter(it.second) }
        for (answer in others) {
            if (CapabilityExchange.rats(answer.message)?.none { it in JOINED_RATS && containers.none { have -> have.first == it } } == true) continue
            val tree = answer.tree ?: continue
            val taken = ArrayList<Pair<String, AsnNode>>()
            for ((rat, container) in containers(tree)) {
                if (rat !in JOINED_RATS || containers.any { it.first == rat }) continue
                val theirs = bandFilter(container)
                if (filter != null && theirs != null && theirs != filter) continue
                if (filter == null) filter = theirs
                containers += rat to container
                taken += rat to container
            }
            if (taken.isNotEmpty()) joined += Joined(answer.message, taken.map { it.first }, taken.map { (rat, container) -> name(rat, container) })
        }
        val eutra = containers.firstOrNull { it.first == "eutra" }?.second
        val nr = containers.firstOrNull { it.first == "nr" }?.second
        val mrdc = containers.firstOrNull { it.first == "eutra-nr" }?.second
        val nrSets = nr?.child("featureSets")?.let(::NrSets)
        val eutraSets = eutra?.find("featureSetsEUTRA-r15")?.let(::EutraSets)
        val qam = NrQam(nr)
        val lteBaseQam = eutra?.let(::lteBaseUlQam).orEmpty()
        val nrca = nr?.child("rf-Parameters")?.let { rf -> combinations(rf, nr.child("featureSetCombinations"), nrSets, eutraSets, qam, eutra, lteBaseQam) }
        val endc = mrdc?.child("rf-ParametersMRDC")?.let { rf -> combinations(rf, mrdc.child("featureSetCombinations"), nrSets, eutraSets, qam, eutra, lteBaseQam) }
        val lte = eutra?.let(::lteCombos)
        val requestedNr = LinkedHashSet<Int>()
        val requestedLte = LinkedHashSet<Int>()
        for ((_, container) in containers) {
            container.find("appliedFreqBandListFilter")?.children?.forEach { entry ->
                entry.child("bandInformationNR")?.child("bandNR")?.int()?.let { requestedNr += it }
                entry.child("bandInformationEUTRA")?.child("bandEUTRA")?.int()?.let { requestedLte += it }
            }
        }
        eutra?.find("requestedBands-r11")?.children?.forEach { band -> band.int()?.let { requestedLte += it } }
        return Overview(
            lte = lte,
            endc = endc,
            nrca = nrca,
            containers = own.map { (rat, container) -> name(rat, container) },
            requestedLte = requestedLte.sorted(),
            requestedNr = requestedNr.sorted(),
            categoryDl = eutra?.let { category(it, ul = false) },
            categoryUl = eutra?.let { category(it, ul = true) },
            qam1024 = qam.full.sorted(),
            qam1024TwoLayers = qam.twoLayers.sorted(),
            qam1024Lte = (lte.orEmpty() + endc.orEmpty()).asSequence().flatMap { it.bands }.filter { !it.nr && 1024 in it.dlQam }.map { it.band }.distinct().sorted().toList(),
            rats = own.map { it.first },
            joined = joined,
            bands = bandsAlone(eutra, nr, qam, lte.orEmpty(), nrca.orEmpty() + endc.orEmpty()),
        )
    }

    // --- Bands alone ---

    /**
     * The phone's bands as combinations of one carrier, LTE first: what each can do without CA. Layers are the most a
     * one-carrier entry of the band has in the lists, else for LTE those of the UE category (TS 36.306 table 4.1-1). LTE
     * modulation is per band (dl-256QAM-r12, ul-64QAM-r12; UL 256-QAM as the combinations' ul-256QAM-r14 says), at the
     * band's widest channel.
     */
    private fun bandsAlone(eutra: AsnNode?, nr: AsnNode?, qam: NrQam, lte: List<CaCombo>, nrLists: List<CaCombo>): List<CaCombo> {
        val out = ArrayList<CaCombo>()
        val list = eutra?.child("rf-Parameters")?.child("supportedBandListEUTRA")?.children.orEmpty()
        if (eutra != null && list.isNotEmpty()) {
            val above64 = eutra.find("supportedBandListEUTRA-v9e0")?.children
            val modulation = eutra.find("supportedBandListEUTRA-v1250")?.children
            val limit = lteLimit(eutra, null)
            val categoryLayers = when (category(eutra, ul = false)) { 1 -> 1; 5 -> 4; 8 -> 8; else -> 2 }
            // Categories 5 and 8 have UL 64-QAM on every band.
            val ul64 = listOf("ue-Category", "ue-Category-v1020").any { eutra.find(it)?.int() in setOf(5, 8) }
            val ul256 = lteUl256(eutra)
            val single = lte.asSequence().flatMap { it.bands }.filter { it.dlClass == 'A' }.groupBy { it.band }
            list.forEachIndexed { i, entry ->
                val band = above64?.getOrNull(i)?.child("bandEUTRA-v9e0")?.int() ?: entry.child("bandEUTRA")?.int() ?: return@forEachIndexed
                val said = single[band].orEmpty()
                val dlQam = when {
                    said.any { 1024 in it.dlQam } -> 1024
                    modulation?.getOrNull(i)?.child("dl-256QAM-r12") != null -> 256
                    else -> 64
                }
                val ulQam = when {
                    band in ul256 -> 256
                    ul64 || modulation?.getOrNull(i)?.child("ul-64QAM-r12") != null -> 64
                    else -> 16
                }
                val up = band !in LTE_DOWN_ONLY
                out += CaCombo(
                    listOf(
                        ComboBand(
                            band, nr = false, dlClass = 'A', dlLayers = listOf(said.maxOfOrNull { it.dlLayers.first() } ?: categoryLayers),
                            ulClass = if (up) 'A' else null, ulLayers = if (up) listOf(1) else emptyList(),
                            dlMhz = listOf(LTE_WIDTH[band] ?: 20), ulQam = if (up) listOf(ulQam) else emptyList(), dlQam = listOf(dlQam),
                        ),
                    ),
                    qam1024Limit = limit.takeIf { dlQam == 1024 },
                )
            }
        }
        val single = nrLists.asSequence().flatMap { it.bands }.filter { it.nr && it.dlClass == 'A' }.groupBy { it.band }
        for (entry in nr?.child("rf-Parameters")?.child("supportedBandListNR")?.children.orEmpty()) {
            val band = entry.child("bandNR")?.int() ?: continue
            val said = single[band].orEmpty()
            // Without a one-carrier entry the layers are not known.
            val layers = listOf(said.maxOfOrNull { it.dlLayers.maxOrNull() ?: 0 } ?: 0)
            val down = band !in NR_UP_ONLY
            val up = band !in NR_DOWN_ONLY
            out += CaCombo(
                listOf(
                    ComboBand(
                        band, nr = true, dlClass = 'A', dlLayers = if (down) layers else emptyList(),
                        ulClass = if (up) 'A' else null, ulLayers = if (up) listOf(said.maxOfOrNull { it.ulLayers.maxOrNull() ?: 0 }?.coerceAtLeast(1) ?: 1) else emptyList(),
                        ulQam = if (up) listOf(if (entry.child("pusch-256QAM") != null) 256 else 64) else emptyList(),
                        dlQam = if (!down) emptyList() else qam.down(band, layers).ifEmpty { if (entry.child("pdsch-256QAM-FR2") != null) listOf(256) else emptyList() },
                    ),
                ),
            )
        }
        return out
    }

    /** Bands with UL 256-QAM in some LTE combination: the -v1430 lists go entry by entry with the ones they extend. */
    private fun lteUl256(eutra: AsnNode): Set<Int> {
        val out = HashSet<Int>()
        for ((name, extension) in listOf(
            "supportedBandCombination-r10" to "supportedBandCombination-v1430", "supportedBandCombinationAdd-r11" to "supportedBandCombinationAdd-v1430",
            "supportedBandCombinationReduced-r13" to "supportedBandCombinationReduced-v1430",
        )) {
            val list = eutra.find(name)?.children ?: continue
            // Bands above 64 have their number in a list beside (the first is 64 there).
            val above64 = if (name == "supportedBandCombination-r10") eutra.find("supportedBandCombination-v1090")?.children else null
            eutra.find(extension)?.children?.forEachIndexed { i, combination ->
                val entry = list.getOrNull(i) ?: return@forEachIndexed
                val bands = (entry.child("bandParameterList-r11") ?: entry.child("bandParameterList-r13") ?: entry).children
                combination.child("bandParameterList-v1430")?.children?.forEachIndexed { j, band ->
                    if (band.child("ul-256QAM-r14") == null) return@forEachIndexed
                    (above64?.getOrNull(i)?.children?.getOrNull(j)?.child("bandEUTRA-v1090")?.int() ?: bands.getOrNull(j)?.children?.firstOrNull { it.name.startsWith("bandEUTRA") }?.int())?.let { out += it }
                }
            }
        }
        return out - 64
    }

    /** The widest channel of an LTE band, MHz, where it is under 20 (TS 36.101 table 5.6.1-1). */
    private val LTE_WIDTH = mapOf(
        5 to 10, 6 to 10, 8 to 10, 11 to 10, 12 to 10, 13 to 10, 14 to 10, 17 to 10, 18 to 15, 19 to 15, 21 to 15, 24 to 10, 26 to 15, 27 to 10,
        29 to 10, 30 to 10, 31 to 5, 34 to 15, 51 to 5, 53 to 10, 54 to 5, 68 to 15, 72 to 5, 73 to 5, 76 to 5, 85 to 10, 87 to 5, 88 to 5, 106 to 3, 111 to 10,
    )

    /** Bands without an uplink of their own: LTE (TS 36.101 table 5.5-1), NR, and NR's supplementary uplinks (TS 38.101-1 table 5.2-1). */
    private val LTE_DOWN_ONLY = setOf(29, 32, 46, 67, 69, 75, 76, 252, 255)
    private val NR_DOWN_ONLY = setOf(29, 67, 75, 76)
    private val NR_UP_ONLY = setOf(80, 81, 82, 83, 84, 86, 89, 95, 97, 98, 99)

    /** RATs whose containers are taken from other answers: the ones with combinations. */
    private val JOINED_RATS = setOf("eutra", "nr", "eutra-nr")

    /** "LTE Rel-15", "NR Rel-17", "EN-DC". */
    private fun name(rat: String, container: AsnNode): String {
        val release = container.child("accessStratumRelease")?.value?.removePrefix("rel")?.let { " Rel-$it" }.orEmpty()
        return when (rat) {
            "eutra" -> "LTE$release"
            "nr" -> "NR$release"
            "eutra-nr" -> "EN-DC"
            else -> rat
        }
    }

    /** The bands a container was filtered by, in the network's order ("B3", "n78"); null where it names none. */
    private fun bandFilter(container: AsnNode): List<String>? = container.find("appliedFreqBandListFilter")?.children?.mapNotNull { entry ->
        entry.child("bandInformationNR")?.child("bandNR")?.int()?.let { "n$it" } ?: entry.child("bandInformationEUTRA")?.child("bandEUTRA")?.int()?.let { "B$it" }
    }?.takeIf { it.isNotEmpty() }

    /** Capability containers in a decoded UE Capability Information: RAT ("eutra", "nr", "eutra-nr") and capability. */
    fun containers(tree: AsnNode): List<Pair<String, AsnNode>> = ArrayList<Pair<String, AsnNode>>().also { collect(tree, it) }

    /**
     * The bands the combination lists of one container name, LTE's and NR's; null for a RAT without such lists. Only the
     * container itself is read, so the layers and modulations of these combinations are not known.
     */
    fun combinedBands(rat: String, container: AsnNode): Pair<List<Int>, List<Int>>? {
        val rf = when (rat) {
            "eutra", "nr" -> container.child("rf-Parameters")
            "eutra-nr" -> container.child("rf-ParametersMRDC")
            else -> null
        } ?: return null
        val combos = if (rat == "eutra") lteCombos(container) else combinations(rf, container.child("featureSetCombinations"), null, null, NrQam(null), null)
        val (nr, lte) = combos.asSequence().flatMap { it.bands }.distinctBy { it.nr to it.band }.partition { it.nr }
        return lte.map { it.band }.sorted() to nr.map { it.band }.sorted()
    }

    private fun collect(node: AsnNode, out: MutableList<Pair<String, AsnNode>>) {
        val rat = node.child("rat-Type")?.value
        val container = node.children.firstOrNull { it.name == "ue-CapabilityRAT-Container" || it.name == "ueCapabilityRAT-Container" }
        if (rat != null && container != null && container.children.isNotEmpty()) {
            out += rat to container
            return
        }
        for (child in node.children) collect(child, out)
    }

    /** Highest DL or UL category the phone reports ("n18" is 18; LTE-M's "m1" doesn't count). */
    private fun category(eutra: AsnNode, ul: Boolean): Int? {
        var best: Int? = null
        fun walk(node: AsnNode) {
            val name = node.name
            if (name.startsWith("ue-Category") && node.value != null && name.startsWith("ue-CategoryUL") == ul && !name.startsWith("ue-CategorySL")) {
                val value = node.value
                if (!value.startsWith("m")) value.filter { it.isDigit() }.toIntOrNull()?.let { best = maxOf(best ?: 0, it) }
            }
            node.children.forEach(::walk)
        }
        walk(eutra)
        return best
    }

    // --- LTE CA ---

    /** Per-band LTE UL baseline QAM (64 where the category or the band list says so, else 16). */
    private fun lteBaseUlQam(eutra: AsnNode): Map<Int, Int> {
        val list = eutra.child("rf-Parameters")?.child("supportedBandListEUTRA")?.children.orEmpty()
        val above64 = eutra.find("supportedBandListEUTRA-v9e0")?.children
        val modulation = eutra.find("supportedBandListEUTRA-v1250")?.children
        val ul64 = listOf("ue-Category", "ue-Category-v1020").any { eutra.find(it)?.int() in setOf(5, 8) }
        val out = HashMap<Int, Int>()
        list.forEachIndexed { i, entry ->
            val band = above64?.getOrNull(i)?.child("bandEUTRA-v9e0")?.int() ?: entry.child("bandEUTRA")?.int() ?: return@forEachIndexed
            out[band] = if (ul64 || modulation?.getOrNull(i)?.child("ul-64QAM-r12") != null) 64 else 16
        }
        return out
    }

    private fun lteCombos(eutra: AsnNode): List<CaCombo> {
        val combos = ArrayList<CaCombo>()
        val limit = lteLimit(eutra, null)
        val baseQam = lteBaseUlQam(eutra)
        fun combo(bands: List<ComboBand>) = CaCombo(bands, qam1024Limit = limit.takeIf { bands.any { 1024 in it.dlQam } })
        // dl-1024QAM-r15 of band j in combination i of a -v1530 list.
        fun qam1024(list: AsnNode?, i: Int, j: Int) =
            list?.children?.getOrNull(i)?.child("bandParameterList-v1530")?.children?.getOrNull(j)?.child("dl-1024QAM-r15") != null
        // ul-256QAM-r14 (or its per-CC list) of band j in combination i of a -v1430 list.
        fun ul256(list: AsnNode?, i: Int, j: Int): AsnNode? =
            list?.children?.getOrNull(i)?.child("bandParameterList-v1430")?.children?.getOrNull(j)
        eutra.find("supportedBandCombination-r10")?.let { list ->
            val above64 = eutra.find("supportedBandCombination-v1090")
            val qam = eutra.find("supportedBandCombination-v1530")
            val ul = eutra.find("supportedBandCombination-v1430")
            list.children.forEachIndexed { i, combination ->
                combos += combo(combination.children.mapIndexedNotNull { j, band ->
                    val number = above64?.children?.getOrNull(i)?.children?.getOrNull(j)?.child("bandEUTRA-v1090")?.int()
                        ?: band.child("bandEUTRA-r10")?.int() ?: return@mapIndexedNotNull null
                    lteBand(
                        number, band.child("bandParametersDL-r10")?.children?.firstOrNull(), band.child("bandParametersUL-r10")?.children?.firstOrNull(),
                        qam1024(qam, i, j), baseQam[number] ?: 16, ul256(ul, i, j),
                    )
                })
            }
        }
        eutra.find("supportedBandCombinationAdd-r11")?.let { list ->
            val qam = eutra.find("supportedBandCombinationAdd-v1530")
            val ul = eutra.find("supportedBandCombinationAdd-v1430")
            list.children.forEachIndexed { i, combination ->
                combos += combo(combination.child("bandParameterList-r11")?.children.orEmpty().mapIndexedNotNull { j, band ->
                    val number = band.child("bandEUTRA-r11")?.int() ?: return@mapIndexedNotNull null
                    lteBand(
                        number, band.child("bandParametersDL-r11")?.children?.firstOrNull(), band.child("bandParametersUL-r11")?.children?.firstOrNull(),
                        qam1024(qam, i, j), baseQam[number] ?: 16, ul256(ul, i, j),
                    )
                })
            }
        }
        eutra.find("supportedBandCombinationReduced-r13")?.let { list ->
            val qam = eutra.find("supportedBandCombinationReduced-v1530")
            val ul = eutra.find("supportedBandCombinationReduced-v1430")
            list.children.forEachIndexed { i, combination ->
                combos += combo(combination.child("bandParameterList-r13")?.children.orEmpty().mapIndexedNotNull { j, band ->
                    val number = band.child("bandEUTRA-r13")?.int() ?: return@mapIndexedNotNull null
                    lteBand(number, band.child("bandParametersDL-r13"), band.child("bandParametersUL-r13"), qam1024(qam, i, j), baseQam[number] ?: 16, ul256(ul, i, j))
                })
            }
        }
        return combos.filter { it.bands.isNotEmpty() }
    }

    /**
     * LTE's DL 1024-QAM limit from RF-Parameters-v1570; [layers], an EN-DC combination's own weighted-layers value,
     * replaces the phone's. Null without a scaling factor.
     */
    private fun lteLimit(eutra: AsnNode?, layers: Int?): Qam1024Limit? {
        val scale = when (eutra?.find("dl-1024QAM-ScalingFactor-r15")?.value) {
            "v1" -> 1.0
            "v1dot2" -> 1.2
            "v1dot25" -> 1.25
            else -> return null
        }
        val value = layers ?: eutra.find("dl-1024QAM-TotalWeightedLayers-r15")?.int() ?: return null
        return Qam1024Limit(scale, 10 + 2 * value)
    }

    /** A band of an LTE combination from its DL and UL parameters (CA-MIMO-ParametersDL/UL of any release). */
    private fun lteBand(band: Int, dl: AsnNode?, ul: AsnNode?, qam1024: Boolean, baseUlQam: Int, ulExt: AsnNode? = null): ComboBand? {
        val dlClass = dl?.children?.firstOrNull { it.name.startsWith("ca-BandwidthClassDL") }?.value?.uppercase()?.firstOrNull() ?: return null
        val carriers = lteCarriers(dlClass)
        val bandLayers = maxOf(
            mimo(dl.children.firstOrNull { it.name.startsWith("supportedMIMO-CapabilityDL") }?.value) ?: 2,
            if (dl.children.any { it.name.startsWith("fourLayerTM3-TM4") && !it.name.contains("perCC") }) 4 else 0,
        )
        // Per carrier where the phone gives it (contiguous carriers of one band, Rel-12 and later).
        val perCc = dl.child("intraBandContiguousCC-InfoList-r13")?.children.orEmpty().map { cc ->
            maxOf(mimo(cc.child("supportedMIMO-CapabilityDL-r12")?.value) ?: bandLayers, if (cc.child("fourLayerTM3-TM4-perCC-r12") != null) 4 else 0)
        }
        val dlLayers = if (perCc.size == carriers) perCc else List(carriers) { bandLayers }
        val ulClass = ul?.children?.firstOrNull { it.name.startsWith("ca-BandwidthClassUL") }?.value?.uppercase()?.firstOrNull()
        val ulLayers = mimo(ul?.children?.firstOrNull { it.name.startsWith("supportedMIMO-CapabilityUL") }?.value) ?: 1
        val ulCarriers = if (ulClass == null) 0 else lteCarriers(ulClass)
        val perUl = ulExt?.child("ul-256QAM-perCC-InfoList-r14")?.children.orEmpty()
        val ulQam = when {
            ulCarriers == 0 -> emptyList()
            perUl.isNotEmpty() -> List(ulCarriers) { i ->
                val node = perUl.getOrNull(i) ?: perUl.last()
                if (node.child("ul-256QAM-perCC-r14") != null) 256 else baseUlQam
            }
            ulExt?.child("ul-256QAM-r14") != null -> List(ulCarriers) { 256 }
            else -> List(ulCarriers) { baseUlQam }
        }
        return ComboBand(
            band = band,
            nr = false,
            dlClass = dlClass,
            dlLayers = dlLayers.sortedDescending(),
            ulClass = ulClass,
            ulLayers = if (ulCarriers == 0) emptyList() else List(ulCarriers) { ulLayers },
            ulQam = ulQam,
            dlQam = if (qam1024) List(dlLayers.size) { 1024 } else emptyList(),
        )
    }

    /** Carriers in an LTE bandwidth class (TS 36.101 table 5.6A-1: B and C two, D three…). */
    private fun lteCarriers(cls: Char): Int = when (cls) {
        'B', 'C' -> 2
        in 'D'..'Z' -> cls - 'A'
        else -> 1
    }

    // --- NR CA and EN-DC ---

    private fun combinations(
        rf: AsnNode, setCombinations: AsnNode?, nrSets: NrSets?, eutraSets: EutraSets?, qam: NrQam, eutra: AsnNode?,
        lteBaseQam: Map<Int, Int> = emptyMap(),
    ): List<CaCombo> {
        // Each combination with its BandCombination-v1570 (the LTE part's own 1024-QAM weighted layers) and whether UL switches.
        val v1570 = rf.child("supportedBandCombinationList-v1570")?.children.orEmpty()
        val combinations = rf.child("supportedBandCombinationList")?.children.orEmpty().mapIndexed { i, it -> Triple(it, v1570.getOrNull(i), false) } +
            rf.child("supportedBandCombinationList-UplinkTxSwitch-r16")?.children.orEmpty().mapNotNull { entry ->
                entry.child("bandCombination-r16")?.let { combination -> Triple(combination, entry.child("bandCombination-v1570"), true) }
            }
        val out = ArrayList<CaCombo>()
        for ((combination, extension, switched) in combinations) {
            val bands = combination.child("bandList")?.children.orEmpty().mapNotNull { it.children.firstOrNull() }
            if (bands.isEmpty()) continue
            val sets = combination.child("featureSetCombination")?.int()?.let { setCombinations?.children?.getOrNull(it) }
            val perBand = sets?.children.orEmpty()
            val ways = perBand.maxOfOrNull { it.children.size } ?: 0
            val variants = LinkedHashSet<CaCombo>()
            for (way in 0 until maxOf(1, ways)) {
                val taken = bands.mapIndexedNotNull { index, band ->
                    // The k-th feature set of each band, or its last if it lists fewer.
                    val choice = perBand.getOrNull(index)?.children?.let { it.getOrNull(way) ?: it.lastOrNull() }?.children?.firstOrNull()
                    // Neither DL nor UL: the band is not part of this variant.
                    if (choice != null && choice.children.all { it.int() == 0 }) return@mapIndexedNotNull null
                    when (band.name) {
                        "nr" -> nrBand(band, choice, nrSets, qam)
                        else -> eutraBand(band, choice, eutraSets, lteBaseQam)
                    }
                }
                if (taken.isNotEmpty()) {
                    val limit = if (taken.any { !it.nr && 1024 in it.dlQam }) lteLimit(eutra, extension?.find("dl-1024QAM-TotalWeightedLayers")?.int()) else null
                    variants += CaCombo(taken.sortedBy { it.nr }, ulSwitched = switched && taken.count { it.ulClass != null } >= 2, qam1024Limit = limit)
                }
            }
            out += variants
        }
        return out
    }

    private fun nrBand(band: AsnNode, choice: AsnNode?, sets: NrSets?, qam: NrQam): ComboBand {
        val number = band.child("bandNR")?.int() ?: 0
        val dlClass = band.child("ca-BandwidthClassDL-NR")?.value?.uppercase()?.firstOrNull() ?: '?'
        val ulClass = band.child("ca-BandwidthClassUL-NR")?.value?.uppercase()?.firstOrNull()
        val down = choice?.child("downlinkSetNR")?.int()
        val up = choice?.child("uplinkSetNR")?.int()
        val dlLayers = if (down != null && sets != null) sets.down(down) else listOf(0)
        val ulLayers = if (up != null && sets != null) sets.up(up) else if (ulClass != null) listOf(0) else emptyList()
        val uplink = ulClass != null && (up == null || up > 0)
        val layers = dlLayers.sortedDescending()
        val dlQam = qam.down(number, layers)
        val ulQam = if (!uplink) emptyList() else {
            val qamBits = if (number in qam.ul256) 256 else 64
            List(ulLayers.size) { qamBits }
        }
        return ComboBand(
            band = number,
            nr = true,
            dlClass = dlClass,
            dlLayers = layers,
            ulClass = if (uplink) ulClass else null,
            ulLayers = if (uplink) ulLayers.sortedDescending() else emptyList(),
            ulQam = ulQam,
            dlQam = dlQam,
            qam1024Scale = if (1024 in dlQam && down != null) sets?.scale1024(down) else null,
        )
    }

    private fun eutraBand(band: AsnNode, choice: AsnNode?, sets: EutraSets?, lteBaseQam: Map<Int, Int>): ComboBand {
        val number = band.child("bandEUTRA")?.int() ?: 0
        val dlClass = band.child("ca-BandwidthClassDL-EUTRA")?.value?.uppercase()?.firstOrNull() ?: '?'
        val ulClass = band.child("ca-BandwidthClassUL-EUTRA")?.value?.uppercase()?.firstOrNull()
        val down = choice?.child("downlinkSetEUTRA")?.int()
        val up = choice?.child("uplinkSetEUTRA")?.int()
        // A one-carrier set for a multi-carrier band (3C with set 1) applies to each carrier.
        val dlLayers = (if (down != null && sets != null) sets.down(down) else emptyList()).let { set ->
            val carriers = lteCarriers(dlClass)
            when {
                set.isEmpty() -> List(carriers) { 0 }
                set.size < carriers -> List(carriers) { set.getOrElse(it) { set.max() } }
                else -> set
            }
        }
        val uplink = ulClass != null && (up == null || up > 0)
        val ulLayers = (if (up != null && sets != null) sets.up(up) else emptyList()).ifEmpty { List(ulClass?.let(::lteCarriers) ?: 0) { 0 } }
        val base = lteBaseQam[number] ?: 16
        val ulQam = if (!uplink) emptyList() else {
            val said = if (up != null && sets != null) sets.ulQam(up, base) else emptyList()
            when {
                said.isEmpty() -> List(ulLayers.size) { base }
                said.size < ulLayers.size -> List(ulLayers.size) { said.getOrElse(it) { said.last() } }
                else -> said
            }
        }
        return ComboBand(
            band = number,
            nr = false,
            dlClass = dlClass,
            dlLayers = dlLayers.sortedDescending(),
            ulClass = if (uplink) ulClass else null,
            ulLayers = if (uplink) ulLayers.sortedDescending() else emptyList(),
            ulQam = if (uplink) ulQam else emptyList(),
            dlQam = if (down != null && sets?.qam1024(down) == true) List(dlLayers.size) { 1024 } else emptyList(),
        )
    }

    /** NR bands with DL 1024-QAM and UL 256-QAM per supportedBandListNR; none without it. */
    private class NrQam(nr: AsnNode?) {
        val full = HashSet<Int>()
        val twoLayers = HashSet<Int>()
        val ul256 = HashSet<Int>()

        init {
            nr?.child("rf-Parameters")?.child("supportedBandListNR")?.children?.forEach { band ->
                val number = band.child("bandNR")?.int() ?: return@forEach
                if (band.child("pdsch-1024QAM-FR1-r17") != null) full += number
                else if (band.child("pdsch-1024QAM-2MIMO-FR1-r17") != null) twoLayers += number
                if (band.child("pusch-256QAM") != null) ul256 += number
            }
        }

        /** Modulation per carrier by its layers; empty if the band has no 1024-QAM. */
        fun down(band: Int, layers: List<Int>): List<Int> = when (band) {
            in full -> layers.map { 1024 }
            // 1024-QAM on two layers carries less than 256-QAM on three or four.
            in twoLayers -> layers.map { if (it <= 2) 1024 else 256 }
            else -> emptyList()
        }
    }

    /** UE-NR-Capability feature sets: a DL or UL set (ids from 1; 0 is none) as per-carrier layers. */
    private class NrSets(sets: AsnNode) {
        private val downlink = sets.child("featureSetsDownlink")?.children.orEmpty()
        private val downlinkPerCc = sets.child("featureSetsDownlinkPerCC")?.children.orEmpty()
        private val uplink = sets.child("featureSetsUplink")?.children.orEmpty()
        private val uplinkPerCc = sets.child("featureSetsUplinkPerCC")?.children.orEmpty()
        private val downlinkV1700 = sets.child("featureSetsDownlink-v1700")?.children.orEmpty()

        /** The DL set's rate factor on 1024-QAM (scalingFactor-1024QAM-FR1-r17); null where not given. */
        fun scale1024(id: Int): Double? = when (downlinkV1700.getOrNull(id - 1)?.child("scalingFactor-1024QAM-FR1-r17")?.value) {
            "f0p4" -> 0.4
            "f0p75" -> 0.75
            "f0p8" -> 0.8
            else -> null
        }

        fun down(id: Int): List<Int> = downlink.getOrNull(id - 1)?.child("featureSetListPerDownlinkCC")?.children.orEmpty().map { cc ->
            val perCc = cc.int()?.let { downlinkPerCc.getOrNull(it - 1) } ?: return@map 0
            mimo(perCc.child("maxNumberMIMO-LayersPDSCH")?.value) ?: 1
        }

        fun up(id: Int): List<Int> = uplink.getOrNull(id - 1)?.child("featureSetListPerUplinkCC")?.children.orEmpty().map { cc ->
            val perCc = cc.int()?.let { uplinkPerCc.getOrNull(it - 1) } ?: return@map 0
            maxOf(
                mimo(perCc.child("mimo-CB-PUSCH")?.child("maxNumberMIMO-LayersCB-PUSCH")?.value) ?: 1,
                mimo(perCc.child("mimo-NonCB-PUSCH")?.child("maxNumberMIMO-LayersNonCB-PUSCH")?.value) ?: 1,
            )
        }
    }

    /** UE-EUTRA-Capability featureSetsEUTRA-r15: sets count from 1, their per-carrier sets from 0. */
    private class EutraSets(sets: AsnNode) {
        private val downlink = sets.child("featureSetsDL-r15")?.children.orEmpty()
        private val downlinkPerCc = sets.child("featureSetsDL-PerCC-r15")?.children.orEmpty()
        private val uplink = sets.child("featureSetsUL-r15")?.children.orEmpty()
        private val uplinkPerCc = sets.child("featureSetsUL-PerCC-r15")?.children.orEmpty()
        private val downlinkV1550 = sets.child("featureSetsDL-v1550")?.children.orEmpty()

        /** Whether the DL set has 1024-QAM (featureSetsDL-v1550, same order as featureSetsDL-r15). */
        fun qam1024(id: Int): Boolean = downlinkV1550.getOrNull(id - 1)?.child("dl-1024QAM-r15") != null

        fun down(id: Int): List<Int> = downlink.getOrNull(id - 1)?.child("featureSetPerCC-ListDL-r15")?.children.orEmpty().map { cc ->
            val perCc = cc.int()?.let { downlinkPerCc.getOrNull(it) } ?: return@map 0
            maxOf(mimo(perCc.child("supportedMIMO-CapabilityDL-MRDC-r15")?.value) ?: 2, if (perCc.child("fourLayerTM3-TM4-r15") != null) 4 else 0)
        }

        fun up(id: Int): List<Int> = uplink.getOrNull(id - 1)?.child("featureSetPerCC-ListUL-r15")?.children.orEmpty().map { cc ->
            val perCc = cc.int()?.let { uplinkPerCc.getOrNull(it) } ?: return@map 0
            mimo(perCc.children.firstOrNull { it.name.startsWith("supportedMIMO-CapabilityUL") }?.value) ?: 1
        }

        /** UL modulation per carrier of set [id], or empty if the set names none. */
        fun ulQam(id: Int, base: Int): List<Int> = uplink.getOrNull(id - 1)?.child("featureSetPerCC-ListUL-r15")?.children.orEmpty().map { cc ->
            val perCc = cc.int()?.let { uplinkPerCc.getOrNull(it) } ?: return@map base
            if (perCc.child("ul-256QAM-r15") != null) 256 else base
        }
    }

    /** "twoLayers" → 2, "fourLayers" → 4, "eightLayers" → 8, "oneLayer" → 1. */
    private fun mimo(value: String?): Int? = when (value) {
        "oneLayer" -> 1
        "twoLayers" -> 2
        "fourLayers" -> 4
        "eightLayers" -> 8
        else -> null
    }

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    private fun AsnNode.int(): Int? = value?.toIntOrNull()
}
