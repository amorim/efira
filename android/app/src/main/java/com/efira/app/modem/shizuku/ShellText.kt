package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.DataLink
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.nrGscn
import com.efira.app.modem.ordered

/*
 * What telephony tells the shell user as text (no root, through Shizuku): the registry dump and the radio log. Both are
 * parsed as text because the wording is stable across Android 11–16 (checked against each release's sources), while
 * the classes behind them are hidden and differ.
 */

/**
 * One carrier of a SIM's connection as the radio reports it (a PhysicalChannelConfig). Null fields are ones the radio
 * HAL doesn't carry: before 1.6 there is no band or channel, only width and PCI. Some radios send zeros for those.
 */
data class ShellCarrier(val primary: Boolean, val rat: Rat?, val pci: Int?, val arfcn: Int?, val band: Int?, val bandwidthKhz: Int?)

/**
 * A SIM's part of telephony's registry; a null list was missing from the dump (Android 11 keeps no carriers there).
 * [capacity] is the modem's link estimate, down and up, kbit/s (null: none). Android keeps the last one after the SIM's
 * data connection drops, so it applies only while [dataOn] (null: the dump doesn't say).
 */
class ShellPhone(val carriers: List<ShellCarrier>?, val links: List<DataLink>?, val capacity: Pair<Int?, Int?>? = null, val dataOn: Boolean? = null)

/**
 * Merges the radio's carriers into the SIM's cell list. A carrier already in the list (as a secondary cell, or as a
 * neighbour with levels) becomes that secondary cell; others are added as the radio describes them. The serving cell
 * takes the carrier's width when the list has none.
 *
 * Where the list names the aggregated LTE cells itself (Shannon: SECONDARY_SERVING beside the serving cell),
 * those define the aggregation and the radio's carriers only fill gaps: under load Shannon's carrier list sometimes
 * names a carrier that isn't aggregated (seen on an Exynos 5400 on Telekom). Beside an LTE anchor the list names at
 * most one NR cell (the NR leg's primary), never the leg's other carriers: those come from the radio only.
 *
 * Qualcomm's radio names no channel, and one site often has one PCI on all its bands: such carriers differ by width
 * alone, and their order is not the cells'. A cell then takes a width only where nothing else fits: one it is known to
 * have ([width], kHz), or the only one left. A Snapdragon that gives every SCell the serving cell's channel (SM8650) names
 * none either: two aggregated carriers never share one.
 */
internal fun SimRadio.withCarriers(carriers: List<ShellCarrier>?, width: (RadioCell) -> Int? = { null }): SimRadio {
    val serving = primary ?: return this
    if (carriers.isNullOrEmpty() || (serving.rat != Rat.LTE && serving.rat != Rat.NR)) return this
    val cells = cells.toMutableList()
    carriers.firstOrNull { it.primary && (it.rat ?: serving.rat) == serving.rat && (it.pci == null || serving.pci == null || it.pci == serving.pci) }?.let { own ->
        cells[cells.indexOf(serving)] = serving.copy(bandwidthKhz = serving.bandwidthKhz ?: own.bandwidthKhz, band = serving.band ?: own.band, arfcn = serving.arfcn ?: own.arfcn)
    }
    val servedOn = setOfNotNull(serving.arfcn, carriers.firstOrNull { it.primary }?.arfcn)
    val listsLte = serving.rat == Rat.LTE && cells.any { it.role == CellRole.SECONDARY && it.rat == Rat.LTE }
    // Beside LTE Android can have the leg's levels alone, without its cell. Of several NR carriers nothing tells the leg's
    // primary: it is not always the first (Exynos 5400).
    val leg = if (serving.rat == Rat.LTE) carriers.singleOrNull { !it.primary && it.rat == Rat.NR }?.takeIf { it.pci != null } else null
    // The one NR cell beside an LTE anchor is the leg even as a neighbour: Android's NR state can be a reading ahead of the radio's list.
    val onlyNr = if (serving.rat == Rat.LTE) cells.indices.filter { cells[it].rat == Rat.NR }.singleOrNull() else null
    val taken = HashSet<Int>()
    val alike = LinkedHashMap<Triple<Rat, Int?, Int?>, AlikeCarriers>()
    fun widthOf(index: Int): Int? = cells[index].bandwidthKhz ?: width(cells[index])
    for (given in carriers) {
        if (given.primary) continue
        val rat = given.rat ?: serving.rat
        val carrier = if (rat == Rat.LTE && serving.rat == Rat.LTE && given.arfcn in servedOn) given.copy(arfcn = null) else given
        val listed = rat == Rat.LTE && listsLte
        val group = if (carrier.arfcn != null) null else alike.getOrPut(Triple(rat, carrier.pci, carrier.band), ::AlikeCarriers).also { it.widths += carrier.bandwidthKhz }
        val fitting = cells.indices.filter { index ->
            val cell = cells[index]
            index !in taken && cell.role != CellRole.PRIMARY && (!listed || cell.role == CellRole.SECONDARY) && cell.rat == rat &&
                carrier.pci != null && cell.pci == carrier.pci && sameCarrier(cell, carrier)
        }
        val known = (if (group == null || carrier.bandwidthKhz == null) fitting.firstOrNull()
            else fitting.firstOrNull { widthOf(it) == carrier.bandwidthKhz } ?: fitting.firstOrNull { widthOf(it) == null })
            // A carrier with only a width, or nothing: match an unclaimed secondary cell from Android's list, else its only NR cell.
            ?: if (carrier.pci == null) cells.indices.firstOrNull { it !in taken && cells[it].role == CellRole.SECONDARY && cells[it].rat == rat } ?: onlyNr?.takeIf { rat == Rat.NR && it !in taken } else null
            ?: if (carrier === leg) cells.indices.firstOrNull { it !in taken && cells[it].role == CellRole.SECONDARY && cells[it].rat == Rat.NR && cells[it].pci == null && cells[it].arfcn == null } else null
        if (known != null) {
            val cell = cells[known]
            // A cell goes by its SSB's channel: the carrier's middle is off the SSB raster (TS 38.104 5.4.3.1).
            val channel = carrier.arfcn?.takeIf { cell.rat != Rat.NR || cell.pci != null || carrier.pci == null || nrGscn(it) != null }
            cells[known] = cell.copy(
                role = CellRole.SECONDARY, pci = cell.pci ?: carrier.pci, arfcn = cell.arfcn ?: channel, band = cell.band ?: carrier.band,
                bandwidthKhz = cell.bandwidthKhz ?: carrier.bandwidthKhz.takeIf { group == null },
            )
            taken += known
            group?.cells?.add(known)
        } else if (!listed) {
            cells += RadioCell(rat = rat, role = CellRole.SECONDARY, pci = carrier.pci, arfcn = carrier.arfcn, band = carrier.band, bandwidthKhz = carrier.bandwidthKhz)
            taken += cells.lastIndex
            group?.added?.add(cells.lastIndex)
        }
    }
    for (group in alike.values) {
        val left = group.widths
        val open = group.cells.filter { index ->
            val own = widthOf(index)
            if (own != null && left.remove(own)) cells[index] = cells[index].copy(bandwidthKhz = own)
            own == null
        }
        val only = left.distinct().singleOrNull()
        for (index in open) cells[index] = cells[index].copy(bandwidthKhz = only)
        // Without a cell in doubt the rest are the added ones' own.
        group.added.forEachIndexed { at, index -> cells[index] = cells[index].copy(bandwidthKhz = if (open.isEmpty()) left.getOrNull(at) else only) }
    }
    val secondary = cells.filter { it.role == CellRole.SECONDARY }
    val mode = when {
        serving.rat == Rat.LTE && secondary.any { it.rat == Rat.NR } -> NetworkMode.NR_NSA
        serving.rat == Rat.LTE && mode == NetworkMode.LTE && secondary.any { it.rat == Rat.LTE } -> NetworkMode.LTE_CA
        else -> mode
    }
    // The radio's list names the carriers, so Android's carrier count isn't needed.
    return copy(mode = mode, cells = cells.ordered(), carriers = null)
}

/** Carriers the radio gives no channel, of one PCI and band: the cells matched to them, those added, and all their widths. */
private class AlikeCarriers {
    val cells = ArrayList<Int>()
    val added = ArrayList<Int>()
    val widths = ArrayList<Int?>()
}

/**
 * Widths (kHz) of the LTE carriers a SIM was served on, by network and EARFCN: Android gives a cell's width only while it
 * serves. An operator keeps one width on a channel. Just after a handover Android can still give the previous cell's, so
 * a width counts once it has stood for [SETTLED_MS].
 */
class LteWidths {
    private data class Channel(val mcc: String, val mnc: String, val earfcn: Int)
    private class Served(val channel: Channel, val khz: Int, val since: Long)

    private val known = HashMap<Channel, Int>()

    /** By SIM slot. */
    private val served = HashMap<Int, Served>()

    /** Notes the serving cell's width in [sim] as Android read it at [now] (ms), before any carriers are merged in. */
    @Synchronized
    fun note(sim: SimRadio, now: Long) {
        val channel = sim.primary?.let { channelOf(sim, it) }
        val khz = sim.primary?.bandwidthKhz
        if (channel == null || khz == null) {
            served.remove(sim.slot)
            return
        }
        val before = served[sim.slot]?.takeIf { it.channel == channel && it.khz == khz && now >= it.since }
        if (before == null) served[sim.slot] = Served(channel, khz, now)
        else if (now - before.since >= SETTLED_MS) known[channel] = khz
    }

    /** The width of [cell], of the network that serves [sim]; null if the SIM was not served on its channel yet. */
    @Synchronized
    fun of(sim: SimRadio, cell: RadioCell): Int? = channelOf(sim, cell)?.let { known[it] }

    private fun channelOf(sim: SimRadio, cell: RadioCell): Channel? {
        val serving = sim.primary ?: return null
        if (cell.rat != Rat.LTE) return null
        return Channel(serving.mcc ?: return null, serving.mnc ?: return null, cell.arfcn ?: return null)
    }

    private companion object {
        /** Two readings of Android's cells, 1.5 s apart. */
        const val SETTLED_MS = 3_000L
    }
}

/**
 * True when the cell and the radio's carrier (same PCI) are one carrier: same channel, or channel unknown and, in LTE,
 * no other band (a Galaxy S26 Ultra names the band alone; NR names overlapping bands either way). Shannon
 * reports an NR carrier sometimes by its SSB channel, sometimes by the carrier centre (Exynos 5400: n78 641760 /
 * 643666), while Android's cell list has the SSB: an SSB inside the carrier's width and band belongs to it.
 */
private fun sameCarrier(cell: RadioCell, carrier: ShellCarrier): Boolean {
    val ours = cell.arfcn
    val theirs = carrier.arfcn
    if (ours == null || theirs == null) return cell.rat != Rat.LTE || cell.band == null || carrier.band == null || cell.band == carrier.band
    if (ours == theirs) return true
    if (cell.rat != Rat.NR || (cell.band != null && carrier.band != null && cell.band != carrier.band)) return false
    val halfMhz = (carrier.bandwidthKhz ?: cell.bandwidthKhz ?: return false) / 2000.0
    return kotlin.math.abs(nrArfcnMhz(ours) - nrArfcnMhz(theirs)) <= halfMhz
}

/**
 * Each phone's current link estimate (down, up; kbit/s). Android keeps a SIM's last estimate after its data connection
 * drops or moves to the other SIM, and reports it again when the connection returns (maybe hours old). So an estimate
 * counts only while the connection is up, and after a reconnect only once the modem sends a new one.
 */
class LinkEstimates {
    private val shown = HashMap<Int, Pair<Int?, Int?>>()
    private val dataOn = HashMap<Int, Boolean>()

    /** Stale estimates the registry had when each phone's connection came back up. */
    private val leftOver = HashMap<Int, Pair<Int?, Int?>?>()

    @Synchronized
    operator fun get(phone: Int): Pair<Int?, Int?>? = shown[phone]

    /** Updates from the registry's estimate and data-connection state for a phone. */
    @Synchronized
    fun registry(phone: Int, state: ShellPhone) {
        val on = state.dataOn
        val was = if (on == null) dataOn.remove(phone) else dataOn.put(phone, on)
        when {
            on == false -> leftOver.remove(phone)
            on == true && was == false -> leftOver[phone] = state.capacity
            // A figure other than the stale one is a fresh estimate.
            phone in leftOver && leftOver[phone] != state.capacity -> leftOver.remove(phone)
        }
        set(phone, state.capacity?.takeIf { on != false && phone !in leftOver })
    }

    /** Updates from an estimate logged by RIL (every few seconds while data flows). */
    @Synchronized
    fun log(phone: Int, list: String) {
        leftOver.remove(phone)
        set(phone, RegistryDump.capacity(list)?.takeIf { dataOn[phone] != false })
    }

    @Synchronized
    fun clear() {
        shown.clear()
        dataOn.clear()
        leftOver.clear()
    }

    private fun set(phone: Int, estimate: Pair<Int?, Int?>?) {
        if (estimate != null) shown[phone] = estimate else shown.remove(phone)
    }
}

/** Parses `dumpsys telephony.registry`, by phone (SIM slot, from 0). */
object RegistryDump {
    /** Filters the needed lines on the phone: the whole dump is over 100 KB. */
    const val COMMAND = "dumpsys telephony.registry | grep -E '^ *(Phone Id=|mPhysicalChannelConfigs=|mPreciseDataConnectionStates?=|mLinkCapacityEstimateList=|" +
        "mDataConnectionState=|mDataConnectionLinkProperties=|mConnectedApns=)'"

    /**
     * Each phone's default data connection state (2 = connected), Android 8–17. On 8 and 9 it is the only connection
     * info besides the link properties and each phone's APN types.
     */
    private const val DATA_STATE = "mDataConnectionState="
    private const val OLD_PROPERTIES = "mDataConnectionLinkProperties="
    private const val OLD_APNS = "mConnectedApns="

    /** One data connection as text: per phone on Android 10, the last changed one of any phone on 8–9. */
    private const val ONE_LINK = "mPreciseDataConnectionState="

    private const val PHONE = "Phone Id="
    private const val CARRIERS = "mPhysicalChannelConfigs="
    private const val LINKS = "mPreciseDataConnectionStates="
    private const val CAPACITY = "mLinkCapacityEstimateList="

    fun parse(text: String): Map<Int, ShellPhone> {
        val out = LinkedHashMap<Int, ShellPhone>()
        var phone: Int? = null
        var carriers: List<ShellCarrier>? = null
        var links: List<DataLink>? = null
        var capacity: Pair<Int?, Int?>? = null
        var dataState: Int? = null
        var oldProperties: String? = null
        var phones = 0
        fun close() {
            // Android 8–9: build the default connection from its state and link properties (no APN there).
            if (links == null && dataState != null) links = listOfNotNull(oldProperties?.takeIf { dataState == 2 }?.let { link(0, "CONNECTED", "", "", it, "", "NONE") })
            phone?.let { out[it] = ShellPhone(carriers, links, capacity, dataState?.let { state -> state == 2 }) }
            carriers = null
            links = null
            capacity = null
            dataState = null
            oldProperties = null
        }
        var apnTypes: List<List<String>> = emptyList()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith(PHONE) -> {
                    close()
                    phone = line.removePrefix(PHONE).trim().toIntOrNull()
                }
                line.startsWith(CARRIERS) -> carriers = carriers(line.removePrefix(CARRIERS))
                line.startsWith(LINKS) -> links = links(line.removePrefix(LINKS))
                line.startsWith(CAPACITY) -> capacity = capacity(line.removePrefix(CAPACITY))
                // Android 10 prints it per phone; 8–9 print one after the phones (after mConnectedApns), owned by none.
                line.startsWith(ONE_LINK) && phone != null -> links = links(line.removePrefix(ONE_LINK))
                line.startsWith(DATA_STATE) -> dataState = line.removePrefix(DATA_STATE).trim().toIntOrNull()
                line.startsWith(OLD_PROPERTIES) -> oldProperties = line.removePrefix(OLD_PROPERTIES)
                line.startsWith(OLD_APNS) -> {
                    close()
                    phone = null
                    // "[[default], [ims]]": the APN types of each phone's connections.
                    apnTypes = Regex("""\[([^\[\]]*)]""").findAll(line.removePrefix(OLD_APNS)).map { list -> list.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() } }.toList()
                }
            }
        }
        close()
        // The old dump's APN types go to each phone's default connection.
        for ((index, types) in apnTypes.withIndex()) {
            val state = out[index] ?: continue
            val first = state.links?.singleOrNull()?.takeIf { it.types.isEmpty() } ?: continue
            out[index] = ShellPhone(state.carriers, listOf(first.copy(types = types)), state.capacity, state.dataOn)
        }
        return out
    }

    private val ESTIMATE = Regex("""\{mType=(-?\d+), mDownlinkCapacityKbps=(-?\d+), mUplinkCapacityKbps=(-?\d+)\}""")

    /**
     * The modem's whole-link estimate, down and up (`[{mType=2, mDownlinkCapacityKbps=21320, mUplinkCapacityKbps=13}]`,
     * also logged by RIL). Up to radio HAL 1.5 it is reported as the whole link (type 2). From 1.6 the modem gives the
     * whole link and the secondary cell group (NR beside LTE), and Android splits them: primary group (0) = whole −
     * secondary (1), so the two are summed back. A side the modem doesn't estimate (−1) is null.
     */
    fun capacity(list: String): Pair<Int?, Int?>? {
        val estimates = ESTIMATE.findAll(list).associate { it.groupValues[1].toInt() to (estimate(it.groupValues[2]) to estimate(it.groupValues[3])) }
        val whole = estimates[2]
        val primary = estimates[0]
        val secondary = estimates[1]
        fun side(of: (Pair<Int, Int>) -> Int): Int? {
            if (whole != null) return of(whole).takeIf { it >= 0 }
            val first = primary?.let(of)
            val second = secondary?.let(of)?.takeIf { it >= 0 }
            val total = when {
                first == null -> second
                // No primary figure from the modem means nothing was split off.
                first == INVALID -> null
                second == null -> first
                else -> first + second
            }
            return total?.takeIf { it >= 0 }
        }
        val down = side { it.first }
        val up = side { it.second }
        return if (down == null && up == null) null else down to up
    }

    /** Android's LinkCapacityEstimate.INVALID: a side the modem does not estimate. */
    private const val INVALID = -1

    /** kbps, or [INVALID]: some modems (SM8550) answer the largest Int for a side they do not estimate. */
    private fun estimate(kbps: String): Int = kbps.toInt().takeIf { it != Int.MAX_VALUE } ?: INVALID

    private val BRACED = Regex("""\{[^{}]*\}""")
    private val FIELD_PAIR = Regex("""([A-Za-z][A-Za-z0-9]*)=([^,\[\]{}]*)""")
    private val LEADING_M = Regex("""^m(?=[A-Z])""")

    /** Parses a PhysicalChannelConfig list: `[{mConnectionStatus=PrimaryServing,…}, {…}]` (RIL logs the same). */
    fun carriers(list: String): List<ShellCarrier> {
        val entries = BRACED.findAll(list).map { it.value }.toList()
        if (entries.isEmpty()) {
            val trimmed = list.trim()
            return if (trimmed.contains("connectionStatus", ignoreCase = true)) listOfNotNull(carrier(trimmed)) else emptyList()
        }
        return entries.mapNotNull(::carrier)
    }

    private fun carrier(entry: String): ShellCarrier? {
        val fields = HashMap<String, String>()
        for (match in FIELD_PAIR.findAll(entry)) {
            val key = LEADING_M.replaceFirst(match.groupValues[1], "").lowercase()
            fields.putIfAbsent(key, match.groupValues[2].trim())
        }
        fun number(vararg names: String): Int? =
            names.firstNotNullOfOrNull { fields[it]?.toIntOrNull()?.takeIf { n -> n != Int.MAX_VALUE } }
        val primary = when (fields["connectionstatus"]) {
            "PrimaryServing", "1" -> true
            "SecondaryServing", "2" -> false
            else -> return null
        }
        val rawRat = (fields["networktype"] ?: fields["rat"])?.uppercase()
        val rat = when (rawRat) {
            "LTE", "LTE_CA", "13" -> Rat.LTE
            "NR", "NR_SA", "20" -> Rat.NR
            // No RAT given: the caller uses the serving one.
            null, "", "UNKNOWN" -> null
            // 2G and 3G have no carriers to aggregate.
            else -> return null
        }
        val arfcn = number("downlinkchannelnumber", "channelnumber", "earfcn", "nrarfcn", "downlinkearfcn")?.takeIf { it > 0 }
        val band = number("band")?.takeIf { it in 1..261 }
        val rawBw = number("cellbandwidthdownlinkkhz", "cellbandwidthdownlink", "bandwidthdownlinkkhz", "bandwidth")?.takeIf { it > 0 }
        val bandwidthKhz = rawBw?.let { if (it < 1_000) it * 1_000 else it }?.takeIf { it in 1_400..400_000 }
        // A radio that knows none of a carrier's fields sends zeros (SM8550 on Android 15: the NR leg in NSA). PCI 0
        // beside no width, channel and band is that blank, not cell 0.
        val blank = arfcn == null && band == null && bandwidthKhz == null
        val pci = number("physicalcellid", "pci")?.takeIf { it in 0..(if (rat == Rat.LTE) 503 else 1007) && !(it == 0 && blank) }
        return ShellCarrier(
            primary = primary,
            rat = rat,
            pci = pci,
            arfcn = arfcn,
            band = band,
            bandwidthKhz = bandwidthKhz,
        )
    }

    // Android 12 and later; 15 adds the network's id and the default bearer's QoS.
    private val LINK = Regex(
        """ state: (\w+), transport: (\w+), id: (-?\d+)(?:, netId: -?\d+)?, network type: ([^,]+), APN Setting: (.*?), """ +
            """link properties: (.*?)(?:, default QoS: (.*?))?, fail cause: ([\w()x]+)""",
    )

    // Android 11: keyed by APN type, with state and RAT as numbers.
    private val LINK_11 = Regex(
        """Data Connection state: (-?\d+), Network type: (-?\d+), APN types: ([^,]*), APN: ([^,]*), Link properties: (.*?), """ +
            """Fail cause: ([\w()x]+), Apn Setting: (.*?)(?=, \d+=Data Connection state: |\}\s*$)""",
    )

    // Android 10 per phone, and 8–9's single one: no ApnSetting, types and APN apart (8 adds "APN type", a reason).
    private val LINK_10 = Regex(
        """Data Connection state: (-?\d+), Network type: (-?\d+), APN types?: ([^,]*), APN: ([^,]*), (?:Change reason: [^,]*, )?Link properties: (.*?), Fail cause: ([\w()x]*)""",
    )

    /** Parses the registry's PreciseDataConnectionState map. Connections never made (down, no cause) are left out. */
    fun links(map: String): List<DataLink> {
        val found = LINK.findAll(map).map { match ->
            val (state, _, id, network, apn, properties, qos, cause) = match.destructured
            link(id.toIntOrNull() ?: -1, state, network.trim(), apn, properties, qos, cause)
        }.toList().ifEmpty {
            LINK_11.findAll(map).mapIndexed { index, match ->
                val (state, network, _, _, properties, cause, apn) = match.destructured
                link(index, STATES_11[state.toIntOrNull()] ?: state, NETWORKS_11[network.toIntOrNull()] ?: network, apn, properties, "", cause)
            }.toList()
        }.ifEmpty {
            LINK_10.findAll(map).mapIndexed { index, match ->
                val (state, network, types, apn, properties, cause) = match.destructured
                link(index, STATES_11[state.toIntOrNull()] ?: state, NETWORKS_11[network.toIntOrNull()] ?: network, "", properties, "", cause.ifEmpty { "NONE" })
                    .copy(apn = apn.trim().takeIf { it.isNotEmpty() && it != "null" }, types = types.split('|', ',').map { it.trim() }.filter { it in KNOWN_TYPES })
            }.toList()
        }
        // A connection moved to Wi-Fi stays listed on the cellular side too, for as long as it is there: one id and interface,
        // connected on one side and in handover on the other.
        val held = found.filter { it.state == "CONNECTED" && it.id >= 0 && it.iface != null }.map { it.id to it.iface }.toSet()
        // Android 11 lists a connection once per APN type.
        return found.filter { it.state != "DISCONNECTED" || it.failCause != null }
            .filterNot { it.state.startsWith("HANDOVER") && (it.id to it.iface) in held }
            .distinctBy { listOf(it.apn, it.iface, it.state, it.failCause) }
    }

    private val KNOWN_TYPES = setOf("default", "mms", "supl", "dun", "hipri", "fota", "ims", "cbs", "ia", "emergency", "mcx", "xcap", "vsim", "bip", "enterprise", "rcs")

    private fun link(id: Int, state: String, network: String, apn: String, properties: String, qos: String, cause: String): DataLink {
        // "[ApnSetting] name, id, operator, apn, proxy, mmsc, mms proxy, mms port, port, auth, types, protocol, …"
        val parts = apn.substringAfter("] ", apn).split(", ")
        fun isTypes(part: String) = part.split(" | ").all { it in KNOWN_TYPES }
        // The 11th part, or a later one when a comma in the name shifted the parts.
        val types = (parts.getOrNull(10)?.takeIf(::isTypes) ?: parts.drop(4).firstOrNull(::isTypes))?.split(" | ").orEmpty()
        fun group(name: String) = Regex("""$name: \[\s*(.*?)\s*\]""").find(properties)?.groupValues?.get(1)
            ?.split(',')?.map { it.trim().removePrefix("/") }?.filter { it.isNotEmpty() }.orEmpty()
        val addresses = group("LinkAddresses").map { it.substringBefore('/') }
        // 0 is no class (TS 23.203 6.1.7.2, TS 24.501 9.11.4.12): a radio that names none.
        val qci = Regex("""(?:qosClassId|fiveQi)=(\d+)""").find(qos)?.groupValues?.get(1)?.takeIf { it != "0" }
        return DataLink(
            id = id,
            state = state,
            apn = parts.getOrNull(3)?.takeIf { it.isNotEmpty() && it != "null" },
            name = parts.getOrNull(0)?.takeIf { parts.size > 3 && it.isNotEmpty() && it != "null" },
            types = types,
            network = network.takeIf { it.isNotEmpty() && it != "UNKNOWN" },
            iface = Regex("""InterfaceName: (\S+)""").find(properties)?.groupValues?.get(1)?.takeIf { it != "null" },
            ipv4 = addresses.firstOrNull { ':' !in it },
            ipv6 = addresses.firstOrNull { ':' in it },
            dns = group("DnsAddresses"),
            pcscf = group("PcscfAddresses"),
            mtu = Regex("""MTU: (\d+)""").find(properties)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 },
            qci = qci,
            nrQos = qci?.let { "NrQos" in qos },
            // Android 17 appends the code: "NONE(0x0)".
            failCause = cause.takeIf { it != "NONE" && !it.startsWith("NONE(") },
        )
    }

    private val STATES_11 = mapOf(0 to "DISCONNECTED", 1 to "CONNECTING", 2 to "CONNECTED", 3 to "SUSPENDED", 4 to "DISCONNECTING")
    private val NETWORKS_11 = mapOf(
        1 to "GPRS", 2 to "EDGE", 3 to "UMTS", 8 to "HSDPA", 9 to "HSUPA", 10 to "HSPA", 13 to "LTE", 15 to "HSPA+", 16 to "GSM", 18 to "IWLAN",
        19 to "LTE_CA", 20 to "NR",
    )
}

/**
 * Fallback PhysicalChannelConfig reader from `dumpsys phone`: on Android 11 and some OEM builds where
 * `dumpsys telephony.registry` omits `mPhysicalChannelConfigs`, the phone service still prints each phone's carriers.
 */
object PhoneDump {
    const val COMMAND = "dumpsys phone | grep -E 'Phone [0-9]+:|Phone Id=|mPhoneId=|PhysicalChannel|physicalChannel|^ *[Ll]ocal [Ll]ogs'"

    private val PHONE_HEADER = Regex("""Phone\s+(\d+)\s*:""")
    private val PHONE_ID = Regex("""(?i)(?:^|[^A-Za-z])m?phone\s*id\s*[=:]\s*(\d+)""")

    /** First PhysicalChannelConfig list per phone ID before `Local Logs:` (historical dumps below that line are ignored). */
    fun parseCarriers(text: String): Map<Int, List<ShellCarrier>> {
        val out = LinkedHashMap<Int, List<ShellCarrier>>()
        var phone = -1
        for (raw in text.lineSequence()) {
            val trimmed = raw.trimStart()
            if (trimmed.startsWith("local logs", ignoreCase = true)) break
            PHONE_HEADER.find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { phone = it }
            PHONE_ID.find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { phone = it }
            if (phone < 0 || phone in out) continue
            if (raw.contains("mPhysicalChannel", ignoreCase = true) || raw.contains("physicalChannelConfig", ignoreCase = true)) {
                out[phone] = RegistryDump.carriers(raw.substringAfter('=', raw))
            }
        }
        return out
    }
}

/**
 * Modem activity as Android prints a ModemActivityInfo: sleep, idle, receive, and transmit at each of five power
 * levels, ms. Android 13+ splits the last two by RAT; they are summed here.
 */
object ModemActivity {
    class Counters(val txMs: List<Long>, val rxMs: Long, val idleMs: Long, val sleepMs: Long) {
        val total: Long get() = txMs.sum() + rxMs + idleMs + sleepMs
    }

    private val TX = Regex("""mTxTimeMs\[\]=\[([^\]]*)\]""")
    private val RX = Regex("""mRxTimeMs=(-?\d+)""")

    fun parse(text: String): Counters? {
        fun one(name: String) = Regex("""$name=(-?\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull()
        val levels = TX.findAll(text).map { match -> match.groupValues[1].split(',').mapNotNull { it.trim().toLongOrNull() } }.filter { it.isNotEmpty() }.toList()
        if (levels.isEmpty()) return null
        val tx = (0 until levels.maxOf { it.size }).map { level -> levels.sumOf { it.getOrElse(level) { 0L } } }
        return Counters(tx, RX.findAll(text).sumOf { it.groupValues[1].toLongOrNull() ?: 0L }, one("mIdleTimeMs") ?: 0, one("mSleepTimeMs") ?: 0)
    }

    /**
     * Modem activity between two answers. Android 12+ counts from boot, so this is the difference; an answer counting
     * from the previous one (nothing in it exceeds the last) is the span itself. Null when no time passed.
     */
    fun between(before: Counters?, now: Counters): Counters? {
        if (before == null) return null
        val grew = now.txMs.size == before.txMs.size && now.txMs.indices.all { now.txMs[it] >= before.txMs[it] } &&
            now.rxMs >= before.rxMs && now.idleMs >= before.idleMs && now.sleepMs >= before.sleepMs
        val span = if (grew) Counters(now.txMs.indices.map { now.txMs[it] - before.txMs[it] }, now.rxMs - before.rxMs, now.idleMs - before.idleMs, now.sleepMs - before.sleepMs) else now
        return span.takeIf { it.total > 0 }
    }
}

/**
 * Per-call QoS from a radio log line (a SETUP_DATA_CALL response or the changing call list): the default bearer's QCI
 * and the dedicated bearers. The radio HAL reports them from 1.6; earlier the line has "null" and an empty list.
 */
object DataCallQos {
    /** The radio log's name of the list of all calls; the response to a setup has one call. */
    const val LIST = "UNSOL_DATA_CALL_LIST_CHANGED"

    /**
     * [nrQos]: whether the default QoS is a 5G one (NrQos), [qci] then being a 5QI; null without a default QoS.
     * [iface]: as written, null for a call without one (a setup that failed); Xiaomi's text runs on into the addresses.
     */
    class Call(
        val cid: Int, val qci: String?, val flows: List<com.efira.app.modem.QosFlow>, val nrQos: Boolean? = null, val iface: String? = null,
        val pduSession: Int? = null, val sst: Int? = null, val sd: String? = null,
    )

    // Telephony's own text (DataCallResponse) and, from Android 13, the radio HAL's AIDL form
    // (SetupDataCallResult{cause: NONE, cid: 18, …, defaultQos: Qos.eps(EpsQos{qci: 5, …}), qosSessions: […]}).
    private val CID = Regex("""\bcid[=:]\s*(-?\d+)""")
    private val IFACE = Regex("""\bifname(?:=|: ?)([^\s,}\]]+)""")
    private val DEFAULT = Regex("""defaultQos[=:]\s*(?:Qos\.(?:eps|nr)\()?(EpsQos|NrQos) ?\{ ?(?:qosClassId|fiveQi|qci)[=:]\s*(\d+)""")
    private val FLOW = Regex(
        """QosBearerSession\{ ?qosBearerSessionId=(-?\d+) qos=(EpsQos|NrQos) ?\{ ?(?:qosClassId|fiveQi)=(\d+) """ +
            """downlink=Bandwidth ?\{ ?maxBitrateKbps=(-?\d+) guaranteedBitrateKbps=(-?\d+) ?\} uplink=Bandwidth ?\{ ?maxBitrateKbps=(-?\d+) guaranteedBitrateKbps=(-?\d+)""",
    )
    private val FLOW_AIDL = Regex(
        """QosSession\{qosSessionId: (-?\d+), qos: Qos\.(?:eps|nr)\((EpsQos|NrQos)\{(?:qci|fiveQi): (\d+), """ +
            """downlink: QosBandwidth\{maxBitrateKbps: (-?\d+), guaranteedBitrateKbps: (-?\d+)\}, uplink: QosBandwidth\{maxBitrateKbps: (-?\d+), guaranteedBitrateKbps: (-?\d+)\}""",
    )

    private val PDU_SESSION = Regex("""\bpduSessionId[=:] ?(\d+)""")
    private val SLICE = Regex("""SliceInfo ?\{ ?(?:mSliceServiceType=|sliceServiceType: )(\w+), (?:mSliceDifferentiator=|sliceDifferentiator: )(-?\d+)""")

    /** Telephony's names of the slice types (TS 23.501 table 5.15.2.2-1). */
    private val SLICES = mapOf("NONE" to 0, "EMBB" to 1, "URLLC" to 2, "MIOT" to 3)

    /** The class of a call's voice (TS 23.203 table 6.1.7-A, TS 23.501 table 5.7.4-1), and those without a guaranteed rate. */
    private const val VOICE = "1"
    internal val NOT_GUARANTEED = setOf("5", "6", "7", "8", "9", "10", "69", "70", "79", "80")

    /** A voice bearer's rate never comes near this: above it the radio service gave bit/s (SM8550: 53000 for EVS 24.4). */
    private const val VOICE_MOST_KBPS = 1_000

    fun parse(rest: String): List<Call> = rest.split("DataCallResponse: {", "SetupDataCallResult{").drop(1).mapNotNull { call ->
        val cid = CID.find(call)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
        val flows = (FLOW.findAll(call) + FLOW_AIDL.findAll(call)).map { match ->
            val (id, kind, qci, down, guaranteedDown, up, guaranteedUp) = match.destructured
            fun rate(text: String) = text.toIntOrNull()?.takeIf { it > 0 }?.let { if (qci == VOICE && it >= VOICE_MOST_KBPS) it / 1_000 else it }
            // The same service has an 8 there for the signalling's class 5.
            fun guaranteed(text: String) = rate(text)?.takeUnless { qci in NOT_GUARANTEED }
            com.efira.app.modem.QosFlow(id.toInt(), qci, rate(down), guaranteed(guaranteedDown), rate(up), guaranteed(guaranteedUp), nrQos = kind == "NrQos")
        }.toList()
        val default = DEFAULT.find(call)?.groupValues
        // As in the registry: 0 is no class.
        val slice = SLICE.find(call)?.groupValues
        val sst = slice?.get(1)?.let { SLICES[it] ?: it.toIntOrNull() }?.takeIf { it > 0 }
        Call(
            cid, default?.get(2)?.takeIf { it != "0" }, flows, default?.takeIf { it[2] != "0" }?.let { it[1] == "NrQos" }, IFACE.find(call)?.groupValues?.get(1),
            // 0 and −1: not given.
            pduSession = PDU_SESSION.find(call)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 },
            sst = sst, sd = slice?.get(2)?.toIntOrNull()?.takeIf { sst != null && it >= 0 }?.let { "%06X".format(it) },
        )
    }
}

/**
 * The QoS of each phone's data calls as the radio log last told it: a list replaces all, a setup adds one. Both come only
 * when a call is made or changes, so what the log held before it was followed is read once as well ([past]).
 */
internal class CallQos {
    private val calls = HashMap<Int, List<DataCallQos.Call>>()

    /** What came while the log's past is being read; null once it is. */
    private var meanwhile: ArrayList<RiljLine>? = null

    /** The log is followed anew: [past] is to come. */
    @Synchronized
    fun anew() {
        meanwhile = ArrayList()
    }

    @Synchronized
    fun on(line: RiljLine) {
        calls[line.phone] = after(calls[line.phone].orEmpty(), line)
        meanwhile?.add(line)
    }

    /** What the log held, oldest first; it may end with lines [on] had already. Empty when it could not be read. */
    @Synchronized
    fun past(lines: List<RiljLine>) {
        for ((phone, told) in (lines + meanwhile.orEmpty()).groupBy { it.phone }) {
            val before = if (lines.any { it.phone == phone }) emptyList() else calls[phone].orEmpty()
            calls[phone] = told.fold(before, ::after)
        }
        meanwhile = null
    }

    private fun after(known: List<DataCallQos.Call>, line: RiljLine): List<DataCallQos.Call> {
        if (line.request) return known
        val told = DataCallQos.parse(line.rest).filter { it.cid >= 0 }
        if (line.name == DataCallQos.LIST) return told
        return known.filter { old -> told.none { it.cid == old.cid || it.iface != null && it.iface == old.iface } } + told
    }

    /**
     * [link] with its class and dedicated bearers. HyperOS on Android 17 gives the shell a registry with every id as -1 and
     * no QoS: the interface tells the call there. A connection over Wi-Fi has ids of its own.
     */
    @Synchronized
    fun named(phone: Int, link: com.efira.app.modem.DataLink): com.efira.app.modem.DataLink {
        val call = calls[phone].orEmpty().lastOrNull {
            val same = sameIface(it.iface, link)
            if (link.id >= 0) it.cid == link.id && same != false else same == true
        } ?: return link
        return link.copy(
            qci = link.qci ?: call.qci, nrQos = if (link.qci != null) link.nrQos else call.nrQos, flows = call.flows,
            pduSession = call.pduSession, sst = call.sst, sd = call.sd,
        )
    }

    /**
     * Whether [written], a call's interface in the radio log, is [link]'s; null when that cannot be told. Xiaomi's firmware
     * writes the addresses right after it, the last character of each group as x: "ccmni319x.x.x.x/32" is ccmni3 with
     * 192.0.2.7, so the name alone would leave ccmni3 and ccmni31 apart by a guess.
     */
    private fun sameIface(written: String?, link: com.efira.app.modem.DataLink): Boolean? {
        val iface = link.iface ?: return null
        return when {
            written == null -> null
            written == iface -> true
            !written.startsWith(iface) -> false
            listOfNotNull(link.ipv4, link.ipv6).any { written.startsWith(iface + GROUP_END.replace(it, "x")) } -> true
            else -> null
        }
    }

    private companion object {
        val GROUP_END = Regex("""[0-9A-Fa-f](?=[.:]|$)""")
    }
}

/** A radio log line from telephony's Java side (tag RILJ). */
class RiljLine(
    /** System.currentTimeMillis() on the phone when it was logged. */
    val at: Long,
    /** The phone (SIM slot, from 0). */
    val phone: Int,
    /** A request to the modem, not a response or an unsolicited message. */
    val request: Boolean,
    /** "SETUP_DATA_CALL", "UNSOL_NITZ_TIME_RECEIVED"… */
    val name: String,
    /** The text after the name, without the trailing phone tag. */
    val rest: String,
)

object RadioLog {
    /** The log from now on, RILJ only, each line stamped in epoch seconds. */
    val COMMAND = arrayOf("logcat", "-b", "radio", "-v", "epoch", "-T", "1", "RILJ:D", "*:S")

    /** The data calls the log still holds, for [CallQos.past]; ends with 0 when there are none. */
    const val PAST_CALLS = "logcat -d -b radio -v epoch RILJ:D '*:S' | grep -E '< (SETUP_DATA_CALL|${DataCallQos.LIST})' | tail -n 120"

    /** The same plus MediaTek rild's AT-tagged lines: AT commands and the modem's answers. */
    val COMMAND_WITH_AT = arrayOf("logcat", "-b", "radio", "-v", "epoch", "-T", "1", "RILJ:D", "AT:I", "*:S")

    /** The same plus Samsung telephony's own lines ([SamsungRrcLog]) and, in the main log, its IMS service's and sound engine's ([SamsungCallLog]). */
    val COMMAND_WITH_SAMSUNG = arrayOf(
        "logcat", "-b", "radio", "-b", "main", "-v", "epoch", "-T", "1", "RILJ:D", "SEM_RILJ:D", "${SamsungCallLog.NAME}:I",
        *SamsungCallLog.ENGINE.map { "$it:I" }.toTypedArray(), "*:S",
    )

    // "         1794955750.744  3011  3159 D RILJ    :  [0][1800]< GET_CELL_INFO_LIST […] [SUB0]": the leading phone
    // index is Qualcomm's addition; the trailing tag is [PHONE0] in AOSP and [SUB0] in Qualcomm's code.
    private val LINE = Regex("""^\s*(\d+)\.(\d{3})\s+\d+\s+\d+\s+\w\s+RILJ\s*:\s*(?:\[\d\])?\[\w+\]\s*([<>])\s*([A-Z0-9_]+)[ ,]?(.*?)(?:\s*\[(?:PHONE|SUB)(\d)\])?\s*$""")

    fun parse(line: String): RiljLine? {
        val match = LINE.find(line) ?: return null
        val (seconds, millis, way, name, rest, phone) = match.destructured
        return RiljLine((seconds.toLongOrNull() ?: return null) * 1000 + millis.toInt(), phone.toIntOrNull() ?: 0, way == ">", name, rest.trim())
    }
}

/**
 * Events from the radio log without root, per phone: registration changes (with the network's reject cause), data
 * calls set up, failed and torn down, network time, radio and modem going down. The first state seen only
 * initialises; an event is a change.
 */
class RadioLogEvents {
    class Event(val phone: Int, val at: Long, val title: String, val detail: String?)

    private class Phone {
        val registration = HashMap<String, String>()
        var ims: Boolean? = null
        var radio: Int? = null
    }

    private val phones = HashMap<Int, Phone>()

    @Synchronized
    fun on(line: RiljLine): List<Event> {
        val phone = phones.getOrPut(line.phone) { Phone() }
        val out = ArrayList<Event>(1)
        fun add(title: String, detail: String?) = out.add(Event(line.phone, line.at, title, detail?.ifEmpty { null }))
        val failed = !line.request && ERROR.containsMatchIn(line.rest)
        when (line.name) {
            "DATA_REGISTRATION_STATE", "VOICE_REGISTRATION_STATE" -> if (!line.request && !failed) {
                val domain = if (line.name.startsWith("DATA")) "PS" else "CS"
                val state = registration(line.rest) ?: return out
                val before = phone.registration.put(domain, state)
                if (before != null && before != state) add("${domain}_Registration", state)
            }
            "SETUP_DATA_CALL" -> if (!line.request) {
                val cause = CAUSE.find(line.rest)?.groupValues?.get(1)
                when {
                    failed -> add("Data_Call_Setup_Failure", ERROR.find(line.rest)?.groupValues?.get(1)?.let { "RIL error $it" })
                    cause == null || cause == "0" || cause == "NONE" -> add(
                        "Data_Call_Setup",
                        // Some phones mask the addresses after the interface name and run them together: no name then.
                        // The radio HAL's AIDL (Android 13+) writes "cid: 18, …, ifname: rmnet17, addresses: …".
                        listOfNotNull(
                            Regex("""\bcid[=:]\s*(-?\d+)""").find(line.rest)?.groupValues?.get(1)?.let { "cid $it" },
                            Regex("""\bifname[=:]\s*([^\s,]+),? addresses""").find(line.rest)?.groupValues?.get(1),
                        ).joinToString(", "),
                    )
                    else -> add("Data_Call_Setup_Failure", cause.toIntOrNull()?.let { code -> DATA_CAUSES[code]?.let { "$code ($it)" } ?: "cause $code" } ?: named(cause))
                }
            }
            "DEACTIVATE_DATA_CALL" -> if (line.request) {
                val reason = when (Regex("""reason\s*=\s*(\d+)""").find(line.rest)?.groupValues?.get(1)) {
                    "2" -> "radio off"
                    "3" -> "handover"
                    else -> null
                }
                add("Data_Call_Deactivation", listOfNotNull(Regex("""cid\s*=\s*(\d+)""").find(line.rest)?.groupValues?.get(1)?.let { "cid $it" }, reason).joinToString(", "))
            }
            "UNSOL_NITZ_TIME_RECEIVED" -> add("NITZ", line.rest)
            "IMS_REGISTRATION_STATE" -> if (!line.request && !failed) {
                val now = Regex("""\{\s*(\d+)""").find(line.rest)?.groupValues?.get(1)?.let { it != "0" } ?: return out
                val before = phone.ims
                phone.ims = now
                if (before != null && before != now) add(if (now) "IMS_Registered" else "IMS_Deregistered", null)
            }
            "UNSOL_RESPONSE_RADIO_STATE_CHANGED" -> {
                val now = Regex("""(\d+)\s*$""").find(line.rest)?.groupValues?.get(1)?.toIntOrNull() ?: return out
                val before = phone.radio
                phone.radio = now
                if (before != null && before != now) add(
                    when (now) {
                        0 -> "Radio_Off"
                        10 -> "Radio_On"
                        else -> "Radio_Unavailable"
                    },
                    null,
                )
            }
            "UNSOL_MODEM_RESTART" -> add("Modem_Restart", line.rest)
            "UNSOL_REGISTRATION_FAILED" -> {
                val code = Regex("""causeCode\s*[=:]\s*(\d+)""").find(line.rest)?.groupValues?.get(1)?.toIntOrNull()
                val plmn = Regex("""chosenPlmn\s*[=:]\s*(\d+)""").find(line.rest)?.groupValues?.get(1)
                add("Registration_Failure", listOfNotNull(code?.let(::cause), plmn?.let { "PLMN $it" }).joinToString(", "))
            }
        }
        return out
    }

    /** A registration response as a short phrase ("Home", "Denied, cause 15 (…)"); null when it has none. */
    private fun registration(rest: String): String? {
        val raw = Regex("""regState\s*[=:]\s*(\w+)""").find(rest)?.groupValues?.get(1) ?: return null
        val state = raw.toIntOrNull()?.let { REG_STATES[it] } ?: REG_NAMES[raw] ?: return null
        // A number (HIDL) or the cause name (AIDL: "reasonForDenial: PLMN_NOT_ALLOWED", "NONE").
        val denial = Regex("""reasonForDenial\s*[=:]\s*(\w+)""").find(rest)?.groupValues?.get(1)?.takeIf { it != "0" && it != "NONE" }
        return if (state.startsWith("Denied") && denial != null) "$state, ${denial.toIntOrNull()?.let(::cause) ?: named(denial)}" else state
    }

    private fun cause(code: Int): String = REJECT_CAUSES[code]?.let { "cause $code ($it)" } ?: "cause $code"

    /** An AIDL cause name as words: "PLMN_NOT_ALLOWED" → "PLMN not allowed". */
    private fun named(name: String): String =
        name.lowercase().replace('_', ' ').split(' ').joinToString(" ") { word -> if (word in ACRONYMS) word.uppercase() else word }

    private val ACRONYMS = setOf("plmn", "imsi", "imei", "eps", "hss", "ue", "csg", "msc", "esm", "mac", "apn", "pdn", "pdp", "ggsn", "ipv4", "ipv6", "nssai", "dnn", "lte", "nr", "ims", "qos")

    private fun field(rest: String, name: String): String? = Regex("""\b$name=(\S+)""").find(rest)?.groupValues?.get(1)

    companion object {
        /** Names a line must contain to be parsed; the follower skips all other lines. */
        val NAMES = listOf(
            "_REGISTRATION_STATE", "SETUP_DATA_CALL", "DEACTIVATE_DATA_CALL", "UNSOL_NITZ_TIME_RECEIVED", "UNSOL_RESPONSE_RADIO_STATE_CHANGED",
            "UNSOL_MODEM_RESTART", "UNSOL_REGISTRATION_FAILED",
        )

        private val ERROR = Regex("""^\s*error:?\s+(\S+)""")
        private val CAUSE = Regex("""\bcause[=:]\s*(\w+)""")

        // The radio HAL's RegState, by number (AIDL, Android 13+) and by name (HIDL).
        private val REG_STATES = mapOf(
            0 to "Not registered", 1 to "Home", 2 to "Searching", 3 to "Denied", 4 to "Unknown", 5 to "Roaming",
            10 to "Not registered, emergency only", 12 to "Searching, emergency only", 13 to "Denied, emergency only", 14 to "Unknown, emergency only",
            20 to "Emergency",
        )
        private val REG_NAMES = mapOf(
            "NOT_REG_MT_NOT_SEARCHING_OP" to "Not registered", "REG_HOME" to "Home", "NOT_REG_MT_SEARCHING_OP" to "Searching", "REG_DENIED" to "Denied",
            "UNKNOWN" to "Unknown", "REG_ROAMING" to "Roaming", "NOT_REG_MT_NOT_SEARCHING_OP_EM" to "Not registered, emergency only",
            "NOT_REG_MT_SEARCHING_OP_EM" to "Searching, emergency only", "REG_DENIED_EM" to "Denied, emergency only", "UNKNOWN_EM" to "Unknown, emergency only",
            "REG_EM" to "Emergency",
        )

        // TS 24.008 annex G and TS 24.301 annex A, the causes seen in practice.
        private val REJECT_CAUSES = mapOf(
            2 to "IMSI unknown in HSS", 3 to "illegal UE", 6 to "illegal ME", 7 to "EPS services not allowed", 8 to "EPS and non-EPS services not allowed",
            9 to "UE identity cannot be derived by the network", 10 to "implicitly detached", 11 to "PLMN not allowed", 12 to "tracking area not allowed",
            13 to "roaming not allowed in this tracking area", 14 to "EPS services not allowed in this PLMN", 15 to "no suitable cells in tracking area",
            17 to "network failure", 19 to "ESM failure", 22 to "congestion", 111 to "protocol error",
        )

        // Android's DataFailCause for network-given causes (TS 24.008 section 6.1.3.1.3).
        private val DATA_CAUSES = mapOf(
            8 to "operator determined barring", 26 to "insufficient resources", 27 to "missing or unknown APN", 28 to "unknown PDP address or type",
            29 to "user authentication failed", 30 to "activation rejected by GGSN", 31 to "activation rejected, unspecified",
            32 to "service option not supported", 33 to "service option not subscribed", 34 to "service option out of order", 36 to "regular deactivation",
            50 to "only IPv4 allowed", 51 to "only IPv6 allowed", 52 to "only single bearer allowed", 55 to "multiple connections to the same PDN not allowed",
            65 to "maximum number of PDP contexts reached", 66 to "APN not supported in this network",
        )
    }
}
