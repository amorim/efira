package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/** The algorithms the network chose, by number ([CoreDomain.nameOf]); 0 is none. */
data class Protection(val ciphering: Int?, val integrity: Int?)

/**
 * A core a SIM registers with, by the technology that leads to it. 2G and 3G have two, for calls (CS) and for data
 * (PS): a registration with either holds on both technologies, the protection on the air is each one's own.
 */
enum class CoreDomain(private val algorithms: List<String> = emptyList(), private val prefix: String? = null) {
    /** 33.401 5.1, 33.501 5.11. */
    EPS(listOf("SNOW 3G", "AES", "ZUC")), FIVE_GS(listOf("SNOW 3G", "AES", "ZUC")),
    /** 44.018 10.5.2.9; 24.008 10.5.5.3. */
    GSM_CS(prefix = "A5/"), GSM_PS(prefix = "GEA/"),
    /** 33.102 6.5.6, 6.6.6. */
    UMTS_CS(listOf("KASUMI", "SNOW 3G")), UMTS_PS(listOf("KASUMI", "SNOW 3G"));

    fun nameOf(algorithm: Int): String? = if (algorithm == 0) "None" else prefix?.plus(algorithm) ?: algorithms.getOrNull(algorithm - 1)
}

/** How the phone's last registration with one core went. */
enum class RegistrationOutcome { REGISTERED, REJECTED, DEREGISTERED }

/** Whether LTE hands a call over to 2G or 3G (CS fallback), by what the network answered to a registration for both. */
enum class CsFallback {
    YES,
    /** Registered with the 2G / 3G core for SMS alone (24.301 9.9.3.0A). */
    SMS_ONLY,
    REFUSED,
    /** The phone registered for data alone. */
    NO,
}

/**
 * What a SIM and its network agreed on for one core. Each part is the last one signalled: the radio's protection is
 * chosen anew for every connection, the core's lasts until the next command.
 */
data class NetworkTerms(
    val radio: Protection? = null,
    val core: Protection? = null,
    val outcome: RegistrationOutcome? = null,
    /** Why a registration was rejected, "11 (PLMN not allowed)". */
    val cause: String? = null,
    /**
     * How often the phone tells the network it is still there (T3412, T3512; T3312, also for CS where one update does
     * for both), "54 min"; "deactivated": never. Null for CS that goes by the cell's T3212.
     */
    val periodic: String? = null,
    /** Networks the phone may use like its own, "262-01". */
    val equivalent: List<String> = emptyList(),
    /** LTE, 5G: the network carries IMS calls as data (VoPS), and emergency ones. Null: the accept does not say. */
    val voice: Boolean? = null,
    val emergency: Boolean? = null,
    /** LTE: the SIM may not use NR beside it (restrictDCNR). */
    val dcnrRestricted: Boolean? = null,
    /** LTE: calls over 2G / 3G, and why the network refused them, "18 (CS domain not available)". */
    val fallback: CsFallback? = null,
    val fallbackCause: String? = null,
)

/**
 * Collects [NetworkTerms] per SIM and core from RRC and NAS (root). A modem that encrypts its 5G NAS logs still shows the NAS
 * Security Mode Command inside RRC: it is sent before ciphering starts. What the accept says stays unknown there.
 */
class NetworkTermsTracker(private val decode: (L3Message) -> AsnNode?) {
    private val sims = HashMap<Int, Map<CoreDomain, NetworkTerms>>()
    /** GPRS ciphering the network asked for, by SIM: taken once the phone answers (24.008 4.7.7.2). */
    private val asked = HashMap<Int, Int>()
    /** SIMs on a 2G channel whose start was read, without a command to cipher so far: channels start unciphered. */
    private val plain = HashSet<Int>()
    /** The cores ciphered in the SIM's 3G connection; absent where its start was not read. */
    private val ciphered = HashMap<Int, Set<CoreDomain>>()

    /**
     * True if [message] told any terms, new or not: a session that starts on a processor in use hears the ones that
     * still hold as soon as the network repeats them.
     */
    @Synchronized
    fun on(message: L3Message): Boolean = when (message.layer) {
        L3Layer.LTE_RRC -> message.uplink != true && radio(message, CoreDomain.EPS)
        L3Layer.NR_RRC -> message.uplink != true && radio(message, CoreDomain.FIVE_GS)
        L3Layer.LTE_EMM -> message.name in EPS && decode(message)?.let { eps(message.sim, it) } == true
        L3Layer.NR_MM -> decode(message)?.let { fiveG(message.sim, it) } == true
        L3Layer.GSM_RR -> gsm(message)
        L3Layer.UMTS_RRC -> umts(message)
        L3Layer.GSM_MM -> message.name in CIRCUIT && decode(message)?.let { circuit(message.sim, message.name, it) } == true
        L3Layer.GMM -> message.name in PACKET && decode(message)?.let { packet(message.sim, message.name, it) } == true
        else -> false
    }

    /** Each SIM's terms by core; slot from 0. */
    @Synchronized
    fun snapshot(): Map<Int, Map<CoreDomain, NetworkTerms>> = HashMap(sims)

    private fun radio(message: L3Message, core: CoreDomain): Boolean {
        if (message.name !in RADIO) return false
        val tree = decode(message) ?: return false
        val chosen = when {
            message.name == "Security Mode Command" -> tree
            // A handover from another technology names them, one within LTE only when they change.
            core == CoreDomain.EPS -> tree.find("securityConfigHO")
            // The master bearers' only: a second leg may have its own.
            else -> tree.find("radioBearerConfig")?.find("securityConfig")
        }?.find("securityAlgorithmConfig")
        val told = chosen?.let { config ->
            val protection = Protection(numberOf(config.child("cipheringAlgorithm")?.value), numberOf(config.child("integrityProtAlgorithm")?.value))
            update(message.sim, core) { it.copy(radio = protection) }
        } ?: false
        // In a direct transfer or a reconfiguration, as far as the message is readable.
        val nas = if (core == CoreDomain.FIVE_GS) tree.find("dedicatedNAS-Message") else null
        return (nas != null && fiveG(message.sim, nas)) || told
    }

    private fun eps(sim: Int, root: AsnNode): Boolean {
        val body = root.child("message") ?: root
        fun value(field: String) = body.child(field)?.value
        return when (value("messageType")) {
            "0x42", "0x49" -> {
                val result = value("epsAttachResult") ?: value("epsUpdateResult")
                val cause = value("emmCause")
                calls(sim, result, cause, timer = null)
                val fallback = when {
                    result != null && "combined" in result -> if (value("additionalUpdateResult") == SMS_ONLY) CsFallback.SMS_ONLY else CsFallback.YES
                    cause != null -> CsFallback.REFUSED
                    value("epsAttachResult") != null -> CsFallback.NO
                    // A periodic update is for data alone and leaves the registration for calls as it was.
                    else -> null
                }
                val features = body.child("epsNetworkFeatureSupport")
                fun supported(field: String) = features?.child(field)?.value?.let { it == "supported" }
                update(sim, CoreDomain.EPS) {
                    it.copy(
                        outcome = RegistrationOutcome.REGISTERED, cause = null,
                        // The extended value, where given, is the timer; an update that names none keeps it.
                        periodic = value("t3412ExtendedValue") ?: value("t3412Value") ?: it.periodic, equivalent = networks(body),
                        voice = supported("imsVoiceOverPs"), emergency = supported("emergencyBearerServices"),
                        dcnrRestricted = features?.child("restrictDcnr")?.value?.let { word -> word == "restricted" },
                        fallback = fallback ?: it.fallback, fallbackCause = if (fallback == null) it.fallbackCause else cause.takeIf { fallback == CsFallback.REFUSED },
                    )
                }
            }
            "0x44", "0x4b" -> refused(sim, value("emmCause"), CoreDomain.EPS)
            // An IMSI detach ends the registration for calls and SMS alone (24.301 5.5.2.1), an EPS one 2G's and 3G's
            // for data too: they are one (24.301 5.1.4).
            "0x45" -> detached(sim, value("detachType"), CoreDomain.EPS, *DATA)
            "0x5d" -> secured(sim, CoreDomain.EPS, body)
            else -> false
        }
    }

    private fun fiveG(sim: Int, root: AsnNode): Boolean {
        val body = root.child("message") ?: root
        fun value(field: String) = body.child(field)?.value
        if (value("extendedProtocolDiscriminator") == "5GS session management") return false
        return when (value("messageType")) {
            "0x42" -> {
                // An accept without the field supports none of it (24.501 8.2.7.8). An emergency call may go through LTE.
                val features = body.child("networkFeatureSupport")
                fun supported(field: String) = features?.child(field)?.value.let { it != null && it != "not supported" }
                update(sim, CoreDomain.FIVE_GS) {
                    it.copy(
                        outcome = RegistrationOutcome.REGISTERED, cause = null, periodic = value("t3512Value") ?: it.periodic, equivalent = networks(body),
                        voice = supported("imsVoiceOverPs3gpp"), emergency = supported("emergencyServices") || supported("emergencyFallback"),
                    )
                }
            }
            "0x44" -> refused(sim, value("mmCause"), CoreDomain.FIVE_GS)
            "0x45", "0x47" -> update(sim, CoreDomain.FIVE_GS, change = ::left)
            "0x5d" -> secured(sim, CoreDomain.FIVE_GS, body)
            else -> false
        }
    }

    /** 2G's ciphering of a dedicated channel: calls, SMS and CS signalling. */
    private fun gsm(message: L3Message): Boolean {
        val sim = message.sim
        when (message.name) {
            "Immediate Assignment" -> plain += sim
            "Channel Release" -> plain -= sim
        }
        if (message.name !in GSM) return false
        val setting = decode(message)?.find("cipherModeSetting")?.value ?: return false
        val algorithm = if (setting == "no ciphering") 0 else setting.substringAfterLast("A5/", "").toIntOrNull() ?: return false
        plain -= sim
        return update(sim, CoreDomain.GSM_CS) { it.copy(radio = Protection(algorithm, null)) }
    }

    /** 3G protects each core's traffic by a command of its own. */
    private fun umts(message: L3Message): Boolean {
        val sim = message.sim
        when (message.name) {
            "RRC Connection Setup" -> {
                plain -= sim
                ciphered[sim] = emptySet()
            }
            "RRC Connection Release", "RRC Connection Release-CCCH" -> ciphered.remove(sim)
            "Security Mode Command" -> {
                val tree = decode(message) ?: return false
                val core = when (tree.find("cn-DomainIdentity")?.value) {
                    "cs-domain" -> CoreDomain.UMTS_CS
                    "ps-domain" -> CoreDomain.UMTS_PS
                    else -> return false
                }
                val chosen = numberOf(tree.find("cipheringModeCommand")?.find("startRestart")?.value)
                val before = ciphered[sim]
                // A connection starts unciphered for either core and a command without the setting leaves it as it was
                // (25.331 8.6.3.4, 13.4.1).
                val ciphering = chosen ?: before?.let { if (core in it) sims[sim - 1]?.get(core)?.radio?.ciphering else 0 }
                if (chosen != null && before != null) ciphered[sim] = before + core
                return update(sim, core) { it.copy(radio = Protection(ciphering, numberOf(tree.find("integrityProtectionAlgorithm")?.value))) }
            }
        }
        return false
    }

    /** 2G's and 3G's registration for calls (24.008 4.4). */
    private fun circuit(sim: Int, name: String, body: AsnNode): Boolean = when (name) {
        "Location Updating Accept" -> {
            agreed(sim, body)
            // A network that ciphers does so before it accepts; short exchanges like a detach go without in any network.
            if (sim in plain) update(sim, CoreDomain.GSM_CS) { it.copy(radio = Protection(0, null)) }
            update(sim, *CALLS) { it.copy(outcome = RegistrationOutcome.REGISTERED, cause = null, periodic = body.child("perMsT3212")?.value) }
        }
        "Location Updating Reject" -> refused(sim, body.child("rejectCause")?.value, *CALLS)
        "IMSI Detach Indication" -> update(sim, *CALLS, change = ::left)
        else -> false
    }

    /** 2G's and 3G's registration for data and GPRS ciphering (24.008 4.7). */
    private fun packet(sim: Int, name: String, body: AsnNode): Boolean {
        fun value(field: String) = body.child(field)?.value
        return when (name) {
            "Attach Accept", "Routing Area Update Accept" -> {
                val timer = value("t3312ExtendedValue") ?: value("periodicRaUpdateTimer")
                agreed(sim, body)
                calls(sim, value("attachResult") ?: value("updateResult"), value("gmmCause"), timer)
                update(sim, *DATA) { it.copy(outcome = RegistrationOutcome.REGISTERED, cause = null, periodic = timer) }
            }
            "Attach Reject", "Routing Area Update Reject" -> {
                val cause = value("gmmCause")
                refusedWhole(sim, cause)
                update(sim, CoreDomain.GSM_PS) { it.copy(radio = null) }
                refused(sim, cause, *DATA)
            }
            "Detach Request" -> {
                // Only a detach without a re-attach is told by its cause (24.008 4.7.4.2.2).
                val cause = value("gmmCause")?.takeIf { value("detachType")?.contains("not required") == true }
                if (codeOf(cause) == IMSI_UNKNOWN) return refused(sim, cause, *CALLS)
                refusedWhole(sim, cause)
                detached(sim, value("detachType"), *DATA)
            }
            // On 3G the algorithm waits for a move to 2G (24.008 4.7.7.2), so it is 2G's wherever it was named.
            "Authentication and Ciphering Request" -> {
                codeOf(value("cipheringAlgorithm"))?.let { asked[sim] = it }
                false
            }
            "Authentication and Ciphering Response" -> asked.remove(sim)?.let { algorithm ->
                update(sim, CoreDomain.GSM_PS) { it.copy(radio = Protection(algorithm, null)) }
            } ?: false
            // The phone did not accept the network's answer, or the network the phone's.
            "Authentication and Ciphering Failure", "Authentication and Ciphering Reject" -> {
                asked.remove(sim)
                false
            }
            else -> false
        }
    }

    /**
     * What an accept for data says of calls: a combined one registers the SIM for both and [timer] does for both
     * (24.008 4.7.3.2.3.1), one with a [cause] refused them.
     */
    private fun calls(sim: Int, result: String?, cause: String?, timer: String?) {
        if (result != null && "combined" in result) update(sim, *CALLS) { it.copy(outcome = RegistrationOutcome.REGISTERED, cause = null, periodic = timer) }
        else if (cause != null) refused(sim, cause, *CALLS)
    }

    private fun refused(sim: Int, cause: String?, vararg cores: CoreDomain): Boolean =
        update(sim, *cores) { it.copy(outcome = RegistrationOutcome.REJECTED, cause = cause) }

    /** A refusal for data that ends a registration for calls too (24.008 4.7.3.1.4, 4.7.5.1.4). */
    private fun refusedWhole(sim: Int, cause: String?) {
        if (codeOf(cause) in WHOLE && sims[sim - 1]?.get(CoreDomain.GSM_CS)?.outcome == RegistrationOutcome.REGISTERED) refused(sim, cause, *CALLS)
    }

    /** A detach of [type]: "IMSI detach" is for calls, "combined …" for both, any other for [data] alone. */
    private fun detached(sim: Int, type: String?, vararg data: CoreDomain): Boolean {
        val both = type != null && "combined" in type
        val calls = type != null && "IMSI" in type
        if (calls) update(sim, *CALLS, change = ::left)
        if (calls && sims[sim - 1]?.get(CoreDomain.EPS)?.fallback != null) update(sim, CoreDomain.EPS) { it.copy(fallback = CsFallback.NO, fallbackCause = null) }
        if (both || !calls) update(sim, *data, change = ::left)
        return true
    }

    /** Both cores share one list of equivalent networks: every accept replaces or deletes it (24.008 4.1.1.9). */
    private fun agreed(sim: Int, body: AsnNode) {
        val networks = networks(body)
        update(sim, *CALLS, *DATA) { it.copy(equivalent = networks) }
    }

    /** The core's keys outlive a registration (24.301 4.4.2, 24.501 4.4.2): the next one may go on with them, unsaid. */
    private fun left(before: NetworkTerms) = NetworkTerms(core = before.core, outcome = RegistrationOutcome.DEREGISTERED)

    private fun secured(sim: Int, core: CoreDomain, body: AsnNode): Boolean {
        fun chosen(field: String) = body.child(field)?.let { Protection(numberOf(it.child("ciphering")?.value), numberOf(it.child("integrity")?.value)) }
        // 5G's command also names what LTE goes on with after a move there, which sends none of its own (24.501 5.4.2.2).
        if (core == CoreDomain.FIVE_GS) chosen("selectedEpsNasSecurityAlgorithms")?.let { later -> update(sim, CoreDomain.EPS) { it.copy(core = later) } }
        val protection = chosen("selectedNasSecurityAlgorithms") ?: return false
        return update(sim, core) { it.copy(core = protection) }
    }

    /** An accept without the list takes the stored one away (24.301 5.5.1.2.4, 24.501 5.5.1.2.4). */
    private fun networks(body: AsnNode): List<String> = body.child("equivalentPlmns")?.children.orEmpty().mapNotNull { it.value }

    private fun update(sim: Int, vararg cores: CoreDomain, change: (NetworkTerms) -> NetworkTerms): Boolean {
        val known = sims[sim - 1].orEmpty()
        sims[sim - 1] = known + cores.map { it to change(known[it] ?: NetworkTerms()) }
        return true
    }

    /** "11 (PLMN not allowed)", "3 (GEA/3)": the number. */
    private fun codeOf(value: String?): Int? = value?.substringBefore(' ')?.toIntOrNull()

    /** "eea2", "nia2", "128-EEA2", "5G-EA2", "nia3-v1530", "uea1": the algorithm's number. */
    private fun numberOf(name: String?): Int? = name?.let { NUMBER.find(it) }?.groupValues?.get(1)?.toInt()

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    private companion object {
        val NUMBER = Regex("[EI]A(\\d)", RegexOption.IGNORE_CASE)
        val RADIO = setOf("Security Mode Command", "RRC Connection Reconfiguration", "RRC Reconfiguration", "DL Information Transfer")
        val EPS = setOf(
            "Attach Accept", "Attach Reject", "Tracking Area Update Accept", "Tracking Area Update Reject", "Detach Request", "Security Mode Command",
        )
        val GSM = setOf("Ciphering Mode Command", "Assignment Command", "Handover Command")
        val CIRCUIT = setOf("Location Updating Accept", "Location Updating Reject", "IMSI Detach Indication")
        val PACKET = setOf(
            "Attach Accept", "Attach Reject", "Routing Area Update Accept", "Routing Area Update Reject", "Detach Request",
            "Authentication and Ciphering Request", "Authentication and Ciphering Response", "Authentication and Ciphering Failure",
            "Authentication and Ciphering Reject",
        )
        val CALLS = arrayOf(CoreDomain.GSM_CS, CoreDomain.UMTS_CS)
        val DATA = arrayOf(CoreDomain.GSM_PS, CoreDomain.UMTS_PS)
        /** The additional update result that leaves a registration for calls with SMS alone (24.301 9.9.3.0A). */
        const val SMS_ONLY = "2"
        /** 24.008 10.5.5.14: the subscriber is unknown for calls alone. */
        const val IMSI_UNKNOWN = 2
        /** Illegal phone or SIM, no service at all, and refusals of the network, the area or the cell. */
        val WHOLE = setOf(3, 6, 8, 11, 12, 13, 15, 25)
    }
}
