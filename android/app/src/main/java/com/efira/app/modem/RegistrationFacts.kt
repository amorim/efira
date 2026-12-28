package com.efira.app.modem

/** A SIM's registration with one core, in words. Null: not known. */
data class CoreRegistration(
    val state: String? = null,
    /** The network gives no service, or only a limited one; [cause]: why it refused, while that holds. */
    val refused: Boolean = false,
    val cause: String? = null,
    /** How often the phone tells the network it is still there, "54 min" or "Never". */
    val periodic: String? = null,
    /** Ciphering, then integrity (2G: ciphering alone), on the air and to the core; open: the network turned one off. */
    val radio: String? = null,
    val radioOpen: Boolean = false,
    val nas: String? = null,
    val nasOpen: Boolean = false,
)

/** What a SIM and its network agreed on ([NetworkTerms]), and what Android adds to it, as one card. */
data class RegistrationFacts(
    /** On LTE and 5G the SIM's one registration, on 2G and 3G the one for calls (CS); [data]: there, the one for data (PS). */
    val main: CoreRegistration,
    val data: CoreRegistration? = null,
    /** The network was chosen by hand: the phone then looks for no other. */
    val manual: Boolean = false,
    /** Networks the phone may use like its own, "262-01". */
    val equivalent: List<String> = emptyList(),
) {
    companion object {
        /**
         * For [sim] on a [rat] cell. [t3212]: on 2G and 3G the cell's own timer, which holds for calls unless the network
         * gave the phone another.
         */
        fun of(sim: ResolvedSim, rat: Rat, agreed: Map<CoreDomain, NetworkTerms>?, network: AndroidNetwork?, t3212: String? = null): RegistrationFacts {
            val manual = network?.manual == true
            if (rat == Rat.LTE || rat == Rat.NR) {
                val core = if (rat == Rat.NR) CoreDomain.FIVE_GS else CoreDomain.EPS
                val terms = agreed?.get(core)
                return RegistrationFacts(coreOf(sim, rat, core, terms, network?.data ?: network?.voice), null, manual, terms?.registered?.equivalent.orEmpty())
            }
            val umts = rat == Rat.WCDMA
            val callCore = if (umts) CoreDomain.UMTS_CS else CoreDomain.GSM_CS
            val dataCore = if (umts) CoreDomain.UMTS_PS else CoreDomain.GSM_PS
            val calls = agreed?.get(callCore)
            val data = agreed?.get(dataCore)
            return RegistrationFacts(
                coreOf(sim, rat, callCore, calls, network?.voice, t3212), coreOf(sim, rat, dataCore, data, network?.data), manual,
                (data?.registered ?: calls?.registered)?.equivalent.orEmpty(),
            )
        }

        private fun coreOf(sim: ResolvedSim, rat: Rat, core: CoreDomain, terms: NetworkTerms?, android: Registration?, t3212: String? = null): CoreRegistration {
            val state = registrationOf(sim, rat, terms, android)
            // 2G protects no integrity.
            fun shown(protection: Protection?) = protection?.let { if (rat == Rat.GSM) it.ciphering?.let(core::nameOf) else protectionText(it, core) }
            return CoreRegistration(
                state?.text, state?.refused == true, terms?.cause?.takeIf { state?.refused == true && terms.outcome == RegistrationOutcome.REJECTED },
                terms?.registered?.let { it.periodic ?: t3212 }?.let(::periodText),
                shown(terms?.radio), terms?.radio?.open == true, shown(terms?.core), terms?.core?.open == true,
            )
        }
    }
}

private val NetworkTerms.registered: NetworkTerms? get() = takeIf { it.outcome == RegistrationOutcome.REGISTERED }

/** True where the network turned ciphering or integrity off. */
private val Protection.open: Boolean get() = ciphering == 0 || integrity == 0

/** "AES / SNOW 3G", ciphering first; the number of an algorithm without a name. */
internal fun protectionText(protection: Protection, core: CoreDomain): String =
    listOf(protection.ciphering, protection.integrity).joinToString(" / ") { number -> number?.let { core.nameOf(it) ?: "$it" } ?: "–" }

/** [refused]: the network gives no service, or only a limited one. */
internal class RegistrationState(val text: String, val refused: Boolean = false)

/**
 * The SIM's registration: limited service as the modem reports it, on LTE the modem's own EMM state (Qualcomm 0xB0EE,
 * TS 24.301 5.1.3.2), else how the last signalled registration went, else [android]'s word. The EMM state is LTE's
 * alone: on 5G SA the modem leaves it at its last value. Roaming is what [android] says: the signalling does not.
 */
internal fun registrationOf(sim: ResolvedSim, rat: Rat, terms: NetworkTerms?, android: Registration? = null): RegistrationState? {
    if (sim.sim.limited) return RegistrationState("Limited service", refused = true)
    val registered = RegistrationState(if (android?.roaming == true) "Registered · Roaming" else "Registered")
    val emm = if (rat == Rat.LTE) sim.sim.diag?.nas?.emm else null
    return when (emm) {
        1 -> RegistrationState("Deregistered", refused = terms?.outcome == RegistrationOutcome.REJECTED)
        2 -> RegistrationState("Registering")
        3 -> registered
        4 -> RegistrationState("Updating area")
        5 -> RegistrationState("Requesting service")
        else -> when (terms?.outcome) {
            RegistrationOutcome.REGISTERED -> registered
            RegistrationOutcome.REJECTED -> RegistrationState("Rejected", refused = true)
            RegistrationOutcome.DEREGISTERED -> RegistrationState("Deregistered")
            null -> registered.takeIf { android?.registered == true }
        }
    }
}

/** A periodic update's timer as the decoders write it; zero, "deactivated" and "no periodic updating" mean never. */
internal fun periodText(timer: String): String = if (timer == "deactivated" || timer == "no periodic updating" || timer.startsWith("0 ")) "Never" else timer
