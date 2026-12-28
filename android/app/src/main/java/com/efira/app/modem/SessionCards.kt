package com.efira.app.modem

import com.efira.app.modem.shizuku.DataCallQos

/**
 * A data connection as the session pages show it: the network's bearer or PDU session from NAS, what NAS did not tell
 * taken from Android's connection, or that connection alone while NAS has not named it (set up before the log began).
 */
data class SessionCard(
    /** The EPS bearer or PDU session identity. */
    val identity: Int?,
    /** As in [Bearer.default]. */
    val default: Boolean?,
    val linked: Int? = null,
    /** The QCI, on 5G the 5QI. */
    val qosClass: String?,
    val state: String = "Active",
    /** The APN, on 5G the DNN. */
    val name: String?,
    val ipv4: String?,
    /** The interface identifier alone, as NAS gives it. */
    val ipv6: String?,
    val ambrDown: String? = null,
    val ambrUp: String? = null,
    val sst: Int? = null,
    val sd: String? = null,
    val flows: List<NrQosFlow> = emptyList(),
    /** Android's dedicated bearers (QoS flows) with a class NAS has not named. */
    val dedicated: List<QosFlow> = emptyList(),
    /** NAS has named it. */
    val agreed: Boolean = true,
)

/** The connections over the mobile network: one over Wi-Fi is no bearer or PDU session of the cell. */
internal val SimSessions.cellularLinks: List<DataLink> get() = links.filter { it.state != "DISCONNECTED" && it.network != "IWLAN" }

/** P-CSCF addresses from NAS ([agreed]), else from Android's connections. */
internal fun SimSessions.proxies(agreed: List<String>): List<String> = agreed.ifEmpty { cellularLinks.flatMap { it.pcscf } }.distinct()

internal fun SimSessions.eutraCards(): List<SessionCard> {
    val dedicated = bearers.filter { it.default == false }.mapNotNull { it.qci }
    return joined(bearers, Bearer::carries, Bearer::apn, { true }) { bearer, link ->
        if (bearer == null) return@joined link!!.card(dedicated)
        val addressed = bearer.ipv4 != null || bearer.ipv6 != null
        SessionCard(
            identity = bearer.identity,
            default = bearer.default,
            linked = bearer.linked,
            qosClass = bearer.qci ?: link?.ownClass,
            name = bearer.apn ?: link?.apn,
            ipv4 = if (addressed) bearer.ipv4 else link?.ipv4,
            ipv6 = if (addressed) bearer.ipv6 else link?.ipv6?.let(::ipv6Interface),
            ambrDown = bearer.ambrDown, ambrUp = bearer.ambrUp,
            dedicated = link?.dedicated(dedicated).orEmpty(),
        )
    }
}

internal fun SimSessions.saCards(): List<SessionCard> = joined(pduSessions, PduSession::carries, PduSession::dnn, PduSession::told) { session, link ->
    if (session == null) return@joined link!!.card(emptyList()).copy(identity = link.pduSession, sst = link.sst, sd = link.sd)
    val addressed = session.ipv4 != null || session.ipv6 != null
    SessionCard(
        identity = session.identity,
        default = true,
        qosClass = session.fiveQi?.toString() ?: link?.ownClass,
        name = session.dnn ?: link?.apn,
        ipv4 = if (addressed) session.ipv4 else link?.ipv4,
        ipv6 = if (addressed) session.ipv6 else link?.ipv6?.let(::ipv6Interface),
        ambrDown = session.ambrDown, ambrUp = session.ambrUp,
        sst = session.sst ?: link?.sst, sd = if (session.sst != null) session.sd else link?.sd,
        flows = session.qosFlows,
        dedicated = link?.dedicated(session.qosFlows.mapNotNull { it.fiveQi?.toString() }).orEmpty(),
    )
}

/**
 * [agreed], the sessions from NAS, each with Android's connection it [carries], and the connections none of them is. The
 * connections' order holds until NAS has named them all, then the network's.
 */
private fun <T : Any> SimSessions.joined(
    agreed: List<T>, carries: (T, DataLink) -> Boolean, name: (T) -> String?,
    /** Whether NAS told more than the identity. */
    told: (T) -> Boolean,
    card: (T?, DataLink?) -> SessionCard,
): List<SessionCard> {
    val links = cellularLinks
    val owners = HashMap<DataLink, T>()
    for (session in agreed) links.firstOrNull { it !in owners && carries(session, it) }?.let { owners[it] = session }
    // Without its APN (Android hides it from apps) and with another address, a connection may still be one of the sessions
    // of its kind: set up anew, and Android's list a step behind.
    val unnamed = links.filter { link -> link !in owners && (link.apn != null || agreed.none { name(it)?.let(::isIms) == link.isIms }) }
    if (unnamed.isEmpty()) return agreed.map { session -> card(session, owners.entries.firstOrNull { it.value === session }?.key) }
    return links.mapNotNull { link -> owners[link]?.let { card(it, link) } ?: if (link in unnamed) card(null, link) else null } +
        // A session known by its number alone is one of the connections above, and nothing tells which.
        agreed.filter { session -> owners.values.none { it === session } && told(session) }.map { card(it, null) }
}

private fun DataLink.card(named: List<String>) = SessionCard(
    identity = null, default = true, qosClass = ownClass, state = stateName, name = apn, ipv4 = ipv4, ipv6 = ipv6?.let(::ipv6Interface),
    dedicated = dedicated(named), agreed = false,
)

/** The connection's state in the pages' words. */
internal val DataLink.stateName: String
    get() = when (state) {
        "CONNECTED" -> "Active"
        "DISCONNECTED" -> "Failed"
        // Moving between LTE and Wi-Fi (Android's DATA_HANDOVER_IN_PROGRESS); its own name doesn't fit the column.
        "HANDOVERINPROGRESS", "HANDOVER_IN_PROGRESS" -> "Handover"
        else -> state.lowercase().replaceFirstChar(Char::uppercase)
    }

/**
 * The default flow listed among the dedicated ones: Samsung's radio service on Snapdragon (SM8850) gives class 0 as the
 * default QoS, and the default flow, with a filter for everything and precedence 255, as the first QoS session.
 */
private val DataLink.defaultFlow: QosFlow? get() = if (givenClass != null) null else flows.filter { it.qci in DataCallQos.NOT_GUARANTEED }.singleOrNull()

/** Logs of older builds keep the 0 a radio gives for no class. */
private val DataLink.givenClass: String? get() = qci?.takeIf { it != "0" }

/** The class of the default bearer or flow. */
internal val DataLink.ownClass: String? get() = givenClass ?: defaultFlow?.qci

private fun DataLink.dedicated(named: List<String>): List<QosFlow> = defaultFlow.let { own -> flows.filter { it !== own && it.qci !in named } }

private fun isIms(apn: String) = apn.contains("ims", ignoreCase = true)

internal val DataLink.isIms: Boolean get() = if (types.isEmpty()) apn?.let(::isIms) == true else "ims" in types && "default" !in types

/** An APN's operator identifier (TS 23.003 9.1): the network may give it, Android does not. */
private val OPERATOR_PART = Regex("""\.mnc\d{3}\.mcc\d{3}\.gprs$""")

/** Whether a session with this APN and these addresses, as far as NAS told them, is [link]. */
internal fun sameConnection(apn: String?, ipv4: String?, ipv6: String?, link: DataLink): Boolean {
    if (ipv4 != null && ipv4 == link.ipv4) return true
    val mine = apn?.lowercase()?.replace(OPERATOR_PART, "")
    if (mine != null && mine == link.apn?.lowercase()?.replace(OPERATOR_PART, "")) return true
    // A network may give all its sessions the same interface identifier (::2).
    if (mine != null && isIms(mine) != link.isIms) return false
    return ipv6 != null && link.ipv6 != null && ipv6Interface(ipv6).let { it != null && it == ipv6Interface(link.ipv6) }
}

/** The interface identifier (last 64 bits) of [text]: a whole IPv6 address, or the identifier alone with or without colons. */
internal fun ipv6Interface(text: String): String? {
    val address = text.substringBefore('%').lowercase()
    val groups = when {
        ':' !in address -> address.filter(Char::isLetterOrDigit).chunked(4)
        "::" in address -> {
            val (head, tail) = address.split("::", limit = 2).map { side -> side.split(':').filter { it.isNotEmpty() } }
            head + List((8 - head.size - tail.size).coerceAtLeast(0)) { "0" } + tail
        }
        else -> address.split(':')
    }
    return groups.takeIf { it.size == 4 || it.size == 8 }?.takeLast(4)?.joinToString(":") { it.trimStart('0').ifEmpty { "0" } }
}
