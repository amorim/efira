package com.efira.app.modem

/**
 * What a SIM's network offers beside the connection itself: NR next to LTE, and the ways a call may go. Null: not
 * known.
 */
data class NetworkServices(
    /** LTE: the cell offers NR beside it, and the network bars the SIM from it. */
    val endc: Boolean? = null,
    val dcnrRestricted: Boolean? = null,
    /** The network carries IMS calls as data, and the SIM is registered for them. */
    val vops: Boolean? = null,
    val imsVoice: Boolean? = null,
    val emergency: Boolean? = null,
    /** LTE: calls over 2G / 3G, and why the network refused them. */
    val fallback: CsFallback? = null,
    val fallbackCause: String? = null,
) {
    /** The way over 2G / 3G, where a call has no way over IMS. */
    val fallbackInUse: CsFallback? get() = fallback?.takeIf { vops == false || imsVoice == false }

    companion object {
        /**
         * For a SIM on an LTE ([lte]) or NR cell. The network's own word comes first ([terms] of a registration that
         * holds, [endc] from the cell's SIB2), then what [android] keeps: the registration may be older than the log,
         * and some modems encrypt it there.
         */
        fun of(lte: Boolean, endc: Boolean?, terms: NetworkTerms?, android: AndroidSide?): NetworkServices {
            val told = terms?.takeIf { it.outcome == RegistrationOutcome.REGISTERED }
            val network = android?.network
            return NetworkServices(
                endc = endc.takeIf { lte }, dcnrRestricted = if (lte) told?.dcnrRestricted ?: network?.dcnrRestricted else null,
                vops = told?.voice ?: network?.vops, imsVoice = android?.imsVoice, emergency = told?.emergency ?: network?.emergencyBearer,
                fallback = if (lte) told?.fallback else null, fallbackCause = if (lte) told?.fallbackCause else null,
            )
        }
    }
}
