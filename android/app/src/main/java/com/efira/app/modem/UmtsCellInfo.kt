package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/**
 * State from a SIM's 3G RRC signalling (TS 25.331), for any modem: RRC state, the last connection request's cause,
 * uplink DPCH power control, DC-HSDPA's secondary cell, and what the serving cell broadcasts about its uplink.
 */
data class UmtsCellInfo(
    /** "CELL_DCH", "CELL_FACH", "CELL_PCH" or "URA_PCH" as last set by the network; "IDLE" after release. */
    val rrcState: String? = null,
    /** The last RRC Connection Request's establishmentCause in spec spelling ("originatingConversationalCall"). */
    val cause: String? = null,
    /** The uplink DPCH's power control algorithm (1, 2) and algorithm 1's TPC step in dB (1, 2). */
    val powerControlAlgorithm: Int? = null,
    val tpcStepDb: Int? = null,
    /** maxAllowedUL-TX-Power from SIB 3 or 4, dBm: the phone's maximum RACH power. */
    val maxTxPower: Int? = null,
    /** SIB 7 ul-Interference, dBm, as measured by the cell. */
    val ulInterference: Int? = null,
    /** SIB 1's T3212, how often the phone renews its registration for calls: "60 min", "no periodic updating". */
    val t3212: String? = null,
    /** DC-HSDPA's secondary HS-DSCH cell as last configured (dl-SecondaryCellInfoFDD): downlink UARFCN and PSC. */
    val secondaryUarfcn: Int? = null,
    val secondaryPsc: Int? = null,
)

/** Tracks [UmtsCellInfo] per SIM slot (0-based) from 3G RRC messages; [on] returns whether a message changed it. */
class UmtsCellTracker(private val decode: (L3Message) -> AsnNode?) {
    private val slots = HashMap<Int, UmtsCellInfo>()

    fun on(message: L3Message): Boolean {
        if (message.layer != L3Layer.UMTS_RRC) return false
        val slot = message.sim - 1
        val before = slots[slot] ?: UmtsCellInfo()
        val after = read(message, before) ?: return false
        if (after == before) return false
        slots[slot] = after
        return true
    }

    fun snapshot(): Map<Int, UmtsCellInfo> = HashMap(slots)

    private fun read(message: L3Message, info: UmtsCellInfo): UmtsCellInfo? {
        val name = message.name
        // Any release or reject means idle (its cause is the message's detail).
        if (!message.uplink.orFalse() && name.startsWith("RRC Connection Release") || name == "RRC Connection Reject") return info.copy(rrcState = IDLE, secondaryUarfcn = null, secondaryPsc = null)
        if (!wanted(message)) return null
        val tree = decode(message) ?: return null
        var out = info
        tree.find("establishmentCause")?.value?.takeIf { name == "RRC Connection Request" }?.let { out = out.copy(cause = it) }
        tree.find("rrc-StateIndicator")?.value?.let { STATES[it] }?.let { out = out.copy(rrcState = it) }
        tree.find("ul-DPCH-PowerControlInfo")?.find("powerControlAlgorithm")?.children?.firstOrNull()?.let { choice ->
            out = when (choice.name) {
                // TPC-StepSizeFDD: 0 is 1 dB, 1 is 2 dB.
                "algorithm1" -> out.copy(powerControlAlgorithm = 1, tpcStepDb = choice.value?.toIntOrNull()?.let { it + 1 })
                "algorithm2" -> out.copy(powerControlAlgorithm = 2, tpcStepDb = null)
                else -> out
            }
        }
        // "continue" keeps the last one. A message without the element ends DC-HSDPA; the modem's carrier count says so.
        tree.find("dl-SecondaryCellInfoFDD")?.find("newConfiguration")?.let { cell ->
            out = out.copy(secondaryUarfcn = cell.find("uarfcn-DL")?.value?.toIntOrNull(), secondaryPsc = cell.find("primaryScramblingCode")?.value?.toIntOrNull())
        }
        if (broadcast(message)) {
            tree.find("maxAllowedUL-TX-Power")?.value?.toIntOrNull()?.let { out = out.copy(maxTxPower = it) }
            tree.find("ul-Interference")?.value?.toIntOrNull()?.let { out = out.copy(ulInterference = it) }
            tree.find("t3212")?.value?.let { out = out.copy(t3212 = it) }
        }
        return out
    }

    /** Messages that can carry these fields; others are not decoded. */
    private fun wanted(message: L3Message): Boolean = message.uplink != true && (broadcast(message) || message.channel?.startsWith("DL-") == true) ||
        message.name == "RRC Connection Request"

    /** Broadcast: a BCH block (Shannon, MediaTek) or a block the modem reassembled (Qualcomm's "SysInfoType 7"). */
    private fun broadcast(message: L3Message): Boolean = message.channel == "BCCH-BCH" || message.channel == "BCCH-FACH" || message.name.startsWith("SysInfoType")

    private fun Boolean?.orFalse() = this == true

    private companion object {
        const val IDLE = "IDLE"
        val STATES = mapOf("cell-DCH" to "CELL_DCH", "cell-FACH" to "CELL_FACH", "cell-PCH" to "CELL_PCH", "ura-PCH" to "URA_PCH")
    }
}
