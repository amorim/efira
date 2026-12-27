package com.efira.app.modem.sec

/**
 * One periodic diagnostic item of a Shannon (Samsung Exynos) modem read with root, undecoded, as the helper
 * (modemd/efira-sdmd.c) kept it. Logs store rounds in this shape, so replay runs the same decoder as live, including
 * later improvements (undecoded items are kept too).
 */
class SdmItem(
    /** How long before the round the modem sent it, ms (items sent only on change, such as the serving cell, age). */
    val ageMs: Int,
    /** The SDM payload without the modem's trailing zero padding (missing bytes read as zeros). */
    val bytes: ByteArray,
)

class SdmSimRaw(
    /** The SIM slot, from 0 (the modem's radio 1 is slot 0). */
    val slot: Int,
    val subscriptionId: Int,
    val carrier: String,
    /** The phone's SIM list includes this slot. */
    val known: Boolean,
    /** By [SdmRaw.key]: group and command. */
    val items: Map<Int, SdmItem>,
)

/**
 * Keeps the previous report of the items the decoder needs it for ([SdmDecode.lastKey]: metrics 13 and 14), per SIM;
 * the helper keeps only each item's last packet. Reports are told apart by arrival time, not content (without traffic
 * the same zeros come every second). The previous one is given only when nothing can have come between unseen: the two
 * came less than [ADJACENT_MS] apart, or a round saw the older one still last less than [NEXT_REPORT_MS] before the new
 * one came. A 2 s gap is then the modem's, not a late round or a missed report; this needs rounds every 500 ms or less.
 */
class SdmLastReports {
    /** A report, its arrival time, and the last round that saw it as the item's latest (same clock). */
    private class Report(val bytes: ByteArray, val at: Long, var seen: Long)

    /** By slot (high half) and item key: the last report and the one before. */
    private val kept = HashMap<Int, Pair<Report, Report?>>()

    /** Forgets the reports kept, for a new helper or stream. */
    fun clear() = kept.clear()

    /** [items] of [slot] as returned at [now] (ms, any clock), plus previous reports under their keys. */
    fun add(slot: Int, items: Map<Int, SdmItem>, now: Long): Map<Int, SdmItem> {
        var out = items
        for ((key, item) in items) {
            val lastKey = SdmDecode.lastKey(key) ?: continue
            val came = now - item.ageMs
            val id = (slot shl 16) or key
            val held = kept[id]
            val reports = if (held != null && Math.abs(held.first.at - came) <= SAME_REPORT_MS) {
                held.first.seen = now
                held
            } else {
                Report(item.bytes, came, now) to held?.first?.takeIf { came - it.at < ADJACENT_MS || came - it.seen < NEXT_REPORT_MS }
            }
            kept[id] = reports
            val before = reports.second ?: continue
            out = out + (lastKey to SdmItem((now - before.at).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), before.bytes))
        }
        return out
    }

    private companion object {
        /** Two rounds saw the same report when it came this close by their clocks (the modem reports once a second). */
        const val SAME_REPORT_MS = 300

        /** Below the shortest gap between two reports (796 ms over three hours on an Exynos 5400). */
        const val NEXT_REPORT_MS = 700

        /** Under twice that: two reports this close had none between them. */
        const val ADJACENT_MS = 1_500
    }
}

/** One raw round of all SIMs: when it ended and the modem's interface version (ICD, major × 100 + minor). */
class SdmRaw(val at: Long, val icd: Int, val sims: List<SdmSimRaw>) {
    companion object {
        fun key(group: Int, command: Int): Int = (group shl 8) or command

        /**
         * The code a modem signalling packet is logged under (QcLogRaw.code), clear of the Qualcomm log codes the
         * diagnostics helper passes on (all 0xB…).
         */
        fun signalCode(group: Int, command: Int): Int = 0x6000 + ((group and 0x1F) shl 8) + (command and 0xFF)

        fun isSignal(code: Int): Boolean = code in 0x6000..0x7FFF

        /**
         * The modem clock as the helper read it (v39), logged with the signalling under its own code: [QcLogRaw.at] our
         * time, [QcLogRaw.tick] the modem's. No message; com.efira.app.modem.log.TickTimes times what the modem kept by it.
         */
        const val CLOCK = 0x9400

        fun clock(at: Long, tick: Long): com.efira.app.modem.qc.QcLogRaw = com.efira.app.modem.qc.QcLogRaw(0, at, 0, CLOCK, ByteArray(0), tick)
    }
}
