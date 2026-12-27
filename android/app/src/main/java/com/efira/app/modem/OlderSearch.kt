package com.efira.app.modem

/** A channel heard by a search: its level in dBm, null where the modem gave none. */
typealias HeardChannel = Pair<Int, Double?>

/**
 * A search for the channels of a GSM-like technology on a SIM that is on another one ([ModemMonitor.searchOlder]): the
 * SIM is held to [rat] while it listens. [heard]: each channel once, in the order they came, with its last level.
 */
data class OlderSearch(val rat: Rat, val stage: Stage, val heard: List<HeardChannel> = emptyList()) {
    enum class Stage { MOVING, LISTENING, LOCKING, RETURNING, OVER }

    val running: Boolean get() = stage != Stage.OVER

    /** [heard] with [now] added: a channel already there keeps its place, and its level where the new reading has none. */
    fun with(now: List<HeardChannel>): OlderSearch {
        if (now.isEmpty()) return this
        val levels = LinkedHashMap<Int, Double?>()
        for ((channel, level) in heard + now) levels[channel] = level ?: levels[channel]
        return copy(heard = levels.map { it.key to it.value })
    }
}

/** The channels of [rat] in a SIM's reading, the serving one first; empty while it is still on another technology. */
internal fun channelsHeard(sim: ResolvedSim?, rat: Rat): List<HeardChannel> {
    val serving = sim?.primary?.cell
    if (sim == null || serving != null && serving.rat != rat) return emptyList()
    return (listOfNotNull(sim.primary) + sim.neighbours).map { it.cell }.filter { it.rat == rat }
        .mapNotNull { cell -> cell.arfcn?.let { it to (cell.rsrp ?: cell.rssi) } }
}
