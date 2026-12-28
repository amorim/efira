package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/**
 * What an LTE or NR cell broadcasts about using it. Levels are dBm per resource element, like RSRP, and dB.
 * [selection], [idle]: SIB1 was read, and the SIB with the idle thresholds (LTE SIB3, NR SIB2), which tells a field the
 * cell leaves out from one not read yet.
 */
data class CellRules(
    val selection: Boolean = false,
    /** The weakest RSRP and RSRQ a phone may camp on the cell with (q-RxLevMin, q-QualMin). */
    val minLevel: Int? = null,
    val minQuality: Int? = null,
    /** The most a phone may transmit with (p-Max); null after SIB1: as much as it can. */
    val maxPower: Int? = null,
    /** What the cell sends its reference signal with; less the RSRP, that is the path loss. */
    val referencePower: Int? = null,
    val idle: Boolean = false,
    /**
     * dB above [minLevel] under which an idle phone starts to measure its own channel and those of the same or a lower
     * priority (36.304, 38.304 5.2.4.2); null after the SIB: it always does.
     */
    val searchOwn: Int? = null,
    val searchOthers: Int? = null,
    /** Access classes held back, as Signalling names them; empty: none. Null until read (LTE SIB2, NR SIB1). */
    val barring: List<MessageFact>? = null,
    /** The networks SIB1 lists, "262-01" each, the cell's primary one first. */
    val networks: List<String> = emptyList(),
    /** LTE: the TDD frame; null after SIB1: the cell is FDD. */
    val tdd: LteTdd? = null,
    /** LTE: the cell offers this network NR beside it (SIB2 upperLayerIndication-r15); null until read. */
    val endc: Boolean? = null,
) {
    /** The RSRP under which the phone measures its own channel, and other ones. */
    val searchOwnBelow: Int? get() = searchOwn?.let { above -> minLevel?.plus(above) }
    val searchOthersBelow: Int? get() = searchOthers?.let { above -> minLevel?.plus(above) }

    /** How far [rsrp] is above the weakest the cell takes, dB. */
    fun margin(rsrp: Double?): Double? = if (rsrp != null && minLevel != null) rsrp - minLevel else null

    fun pathLoss(rsrp: Double?): Double? = if (rsrp != null && referencePower != null) referencePower - rsrp else null
}

/**
 * Collects [CellRules] from broadcasts (root). SIB1 names its cell by PLMN and cell identity; the system information
 * read right after it on the same SIM is that cell's, as in [VendorTracker]. An NR SIB1 may also come in a handover.
 */
class CellRulesTracker(private val decode: (L3Message) -> AsnNode?) {
    private class Camped(val keys: List<String>, val at: Long, val arfcn: Int?, val pci: Int?)

    /** The least recently read go first. */
    private val cells = object : LinkedHashMap<String, CellRules>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, CellRules>): Boolean = size > KEPT
    }
    private val changed = HashMap<String, CellRules>()
    private val camped = HashMap<Int, Camped>()

    /** True if [message] changed anything; [facts] are what [com.efira.app.modem.asn1.MessageFacts] says of it. */
    @Synchronized
    fun on(message: L3Message, facts: List<MessageFact>): Boolean = when {
        message.uplink == true -> false
        message.layer == L3Layer.LTE_RRC -> lte(message, facts)
        message.layer == L3Layer.NR_RRC -> nr(message, facts)
        else -> false
    }

    /** Current state by [keyOf]. */
    @Synchronized
    fun snapshot(): Map<String, CellRules> = HashMap(cells)

    /** What changed since the last call, by [keyOf]: a session keeps the changes, not a copy of every cell with each. */
    @Synchronized
    fun changes(): Map<String, CellRules> = HashMap(changed).also { changed.clear() }

    private fun lte(message: L3Message, facts: List<MessageFact>): Boolean {
        when (message.name) {
            "System Information Block Type 1" -> {
                val sib1 = decode(message)?.find("systemInformationBlockType1") ?: return false
                val access = sib1.child("cellAccessRelatedInfo") ?: return false
                val identity = access.child("cellIdentity")?.value?.let(::bits) ?: return false
                var mcc: String? = null
                val networks = access.child("plmn-IdentityList")?.children.orEmpty().mapNotNull { entry ->
                    val plmn = entry.child("plmn-Identity") ?: return@mapNotNull null
                    // An entry without an MCC has the one before it (36.331, PLMN-Identity).
                    mcc = digits(plmn.child("mcc")) ?: mcc
                    "${mcc ?: return@mapNotNull null}-${digits(plmn.child("mnc")) ?: return@mapNotNull null}"
                }
                val keys = networks.mapNotNull { key(Rat.LTE, it.substringBefore('-').toIntOrNull() ?: return@mapNotNull null, it.substringAfter('-').toIntOrNull() ?: return@mapNotNull null, identity) }
                camp(message, keys)
                return update(keys) {
                    it.copy(
                        selection = true, minLevel = sib1.child("cellSelectionInfo")?.number("q-RxLevMin")?.times(2),
                        minQuality = sib1.find("q-QualMin-r9")?.value?.toIntOrNull(), maxPower = sib1.number("p-Max"), networks = networks.distinct(),
                        tdd = LteTdd.of(sib1),
                    )
                }
            }
            "System Information" -> {
                val keys = cellOf(message) ?: return false
                val tree = decode(message) ?: return false
                val sib2 = tree.find("sib2")
                val sib3 = tree.find("sib3")
                if (sib2 == null && sib3 == null) return false
                // An entry per network of SIB1, in its order (36.331, plmn-InfoList).
                val offers = sib2?.child("plmn-InfoList-r15")?.children.orEmpty().map { it.child("upperLayerIndication-r15")?.value == "true" }
                val offered = sib2 != null && keys.distinct().map { key -> update(listOf(key)) { it.copy(endc = offers.getOrNull(keys.indexOf(key)) == true) } }.any { it }
                return offered or update(keys) { known ->
                    var rules = known
                    if (sib2 != null) rules = rules.copy(referencePower = sib2.find("referenceSignalPower")?.value?.toIntOrNull(), barring = facts.filter { it.kind in BARRING })
                    // Release 9's values replace the first ones where given.
                    if (sib3 != null) rules = rules.copy(
                        idle = true,
                        searchOwn = (sib3.find("s-IntraSearchP-r9") ?: sib3.find("s-IntraSearch"))?.steps(),
                        searchOthers = (sib3.find("s-NonIntraSearchP-r9") ?: sib3.find("s-NonIntraSearch"))?.steps(),
                    )
                    rules
                }
            }
            else -> return false
        }
    }

    private fun nr(message: L3Message, facts: List<MessageFact>): Boolean {
        val broadcast = message.name == "SIB1"
        if (broadcast || message.name == "RRC Reconfiguration") {
            val tree = decode(message) ?: return false
            val sib1 = if (broadcast) tree else tree.find("dedicatedSIB1-Delivery") ?: return false
            val identities = NciSplit.ofSib1(sib1)
            val networks = identities.map { "${it.mcc}-${it.mnc}" }.distinct()
            val keys = identities.mapNotNull { id ->
                key(Rat.NR, id.mcc.toIntOrNull() ?: return@mapNotNull null, id.mnc.toIntOrNull() ?: return@mapNotNull null, id.nci ?: return@mapNotNull null)
            }
            // The cell a handover names is not the one the message came on.
            if (broadcast) camp(message, keys) else camped.remove(message.sim)
            val selection = sib1.find("cellSelectionInfo")
            return update(keys) {
                it.copy(
                    selection = true, minLevel = selection?.number("q-RxLevMin")?.times(2), minQuality = selection?.number("q-QualMin"),
                    maxPower = sib1.find("frequencyInfoUL")?.number("p-Max"), referencePower = sib1.find("ss-PBCH-BlockPower")?.value?.toIntOrNull(),
                    // The facts of a reconfiguration are not its SIB1's.
                    barring = if (broadcast) facts.filter { fact -> fact.kind in BARRING } else it.barring, networks = networks,
                )
            }
        }
        if (message.name != "SIB2" && message.name != "System Information") return false
        val keys = cellOf(message) ?: return false
        // Qualcomm also logs each SIB by itself: the tree is then the SIB.
        val sib2 = decode(message)?.let { tree -> tree.find("sib2") ?: tree.takeIf { message.name == "SIB2" } } ?: return false
        val serving = sib2.find("cellReselectionServingFreqInfo") ?: return false
        return update(keys) {
            it.copy(idle = true, searchOwn = sib2.find("intraFreqCellReselectionInfo")?.child("s-IntraSearchP")?.steps(), searchOthers = serving.child("s-NonIntraSearchP")?.steps())
        }
    }

    private fun camp(message: L3Message, keys: List<String>) {
        if (keys.isEmpty()) camped.remove(message.sim) else camped[message.sim] = Camped(keys, message.at, message.arfcn, message.pci)
    }

    /** The cell whose SIB1 came just before [message]; null where that is long ago or the log names another one. */
    private fun cellOf(message: L3Message): List<String>? = camped[message.sim]?.takeIf { cell ->
        message.at - cell.at <= VendorTracker.SI_AFTER_SIB1_MS &&
            (cell.arfcn == null || message.arfcn == null || cell.arfcn == message.arfcn && cell.pci == message.pci)
    }?.keys

    private fun update(keys: List<String>, change: (CellRules) -> CellRules): Boolean {
        var news = false
        for (key in keys) {
            val before = cells[key] ?: CellRules()
            val after = change(before)
            if (after == before) continue
            cells[key] = after
            changed[key] = after
            news = true
        }
        return news
    }

    /** A ReselectionThreshold: steps of 2 dB. */
    private fun AsnNode.steps(): Int? = value?.toIntOrNull()?.times(2)

    private fun AsnNode.number(name: String): Int? = child(name)?.value?.toIntOrNull()

    private fun digits(node: AsnNode?): String? = node?.children?.takeIf { it.isNotEmpty() }?.joinToString("") { it.value.orEmpty() }?.takeIf { it.all(Char::isDigit) }

    private fun bits(value: String): Long? = com.efira.app.modem.asn1.ReadableTree.bits(value)?.first

    companion object {
        private const val KEPT = 2000
        private val BARRING = setOf(
            FactKind.BARRING_DATA, FactKind.BARRING_SIGNALLING, FactKind.BARRING_VOICE, FactKind.BARRING_VIDEO, FactKind.BARRING_EMERGENCY,
            FactKind.BARRING_SMS, FactKind.BARRING_ACCESS,
        )

        /** "NR/1-1/4096" (MCC and MNC as numbers, so "01" and "1" match). */
        private fun key(rat: Rat, mcc: Int, mnc: Int, identity: Long): String = "$rat/$mcc-$mnc/$identity"

        /** The cell's key; null if it is neither LTE nor NR or lacks its PLMN or cell ID. */
        fun keyOf(cell: RadioCell): String? {
            if (cell.rat != Rat.LTE && cell.rat != Rat.NR) return null
            return key(cell.rat, cell.mcc?.toIntOrNull() ?: return null, cell.mnc?.toIntOrNull() ?: return null, cell.cellId ?: return null)
        }
    }
}

private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }
