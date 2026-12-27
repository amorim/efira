package com.efira.app.modem.qc

import com.efira.app.modem.Rat

/** Why a SIM on an LTE or NR cell has no carrier in the DIAG helper's figures. */
enum class CarrierGap {
    /** Read over DCI, which has never brought a carrier of this technology: memory-device mode may. */
    DCI,

    /** Another reader holds the memory-device session: DCI is left, or nothing for an external modem. */
    BUSY,

    /** The modem sends none, or none the helper can read. */
    MODEM,

    /** Logs came and stopped under a transfer ([StallWatch]). */
    STALLED,
}

/**
 * Tells a SIM whose carriers are not coming from one still waiting for its first logs. Fed once per round; times are on
 * the uptime clock. Used from the reading thread only.
 */
internal class CarrierWatch {
    /** One SIM in a round. [carriers]: whether the helper listed any for [rat]; null when it gave no figures. */
    class Sim(val slot: Int, val rat: Rat?, val carriers: Boolean?)

    private class Empty(val rat: Rat, val since: Long)

    private val empty = HashMap<Int, Empty>()
    private var memoryDevice: Boolean? = null
    private var last = 0L

    /** Technologies that brought a carrier on any SIM in the current read mode. */
    private val seen = HashSet<Rat>()

    /**
     * The SIMs without carriers for [WAIT_MS] or longer, by slot. [memoryDevice]: the read mode asked for; [session]: the
     * helper's "md" state ("off", "on: …", "busy: …"); [dci]: the logs come over DCI, not a session of the helper's own.
     */
    fun round(now: Long, sims: List<Sim>, memoryDevice: Boolean, session: String, dci: Boolean): Map<Int, CarrierGap> {
        if (memoryDevice != this.memoryDevice) {
            this.memoryDevice = memoryDevice
            empty.clear()
            seen.clear()
        }
        // Reading was paused: the time without rounds says nothing.
        if (now - last > WAIT_MS) empty.clear()
        last = now
        empty.keys.retainAll(sims.mapTo(HashSet()) { it.slot })
        for (sim in sims) {
            val rat = sim.rat
            when {
                rat != Rat.LTE && rat != Rat.NR -> empty.remove(sim.slot)
                sim.carriers == true -> {
                    seen += rat
                    empty.remove(sim.slot)
                }
                // Without figures (the helper starting again) the count neither begins nor ends.
                empty[sim.slot]?.rat != rat -> if (sim.carriers == false) empty[sim.slot] = Empty(rat, now) else empty.remove(sim.slot)
            }
        }
        return empty.filterValues { now - it.since >= WAIT_MS }.mapValues { (_, gap) ->
            when {
                session.startsWith("busy") -> CarrierGap.BUSY
                dci && !memoryDevice && session == "off" && gap.rat !in seen -> CarrierGap.DCI
                else -> CarrierGap.MODEM
            }
        }
    }

    companion object {
        /** Longer than the helper holds a silent SIM's carriers (modemd/diag_model.h SILENT_MS, 10 s). */
        const val WAIT_MS = 15_000L
    }
}
