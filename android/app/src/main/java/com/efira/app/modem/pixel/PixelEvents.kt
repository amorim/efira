package com.efira.app.modem.pixel

/**
 * The events a Pixel's Exynos modem hands over when asked to flush them: shared_modem_platform writes each as a line of the main
 * log (tag [TAG], debug level) with the token, the modem's moment and the text the firmware's table makes of it. The same
 * events go to perfetto (`android.pixel.modem_insight`) as bare tokens, 7–8 ms later.
 */
internal object PixelEvents {
    /** The log tag; its lines are written only once the property `log.tag.shamp` lets debug ones through. */
    const val TAG = "shamp"

    /** [at]: the modem's moment, milliseconds since 1970. */
    class Event(val at: Long, val token: Int, val text: String) {
        /** The whole number after `name:` in the text, as the firmware's format prints its arguments. */
        fun number(name: String): Long? = Regex("""\b${Regex.escape(name)}:\s*(-?\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull()
    }

    /** [detail]: what the modem adds. [slot]: from 0. */
    class Told(val slot: Int, val title: String, val detail: String?)

    // "[MINT] [Domain: LTE_RRC_METRICS] [Token: d8823f1e] [Timestamp: 1798463129304]: RRC Connection Setup Success (…)";
    // `[TEA]` instead of `[MINT]` on the Pixel 10.
    private val LINE = Regex("""\[(?:MINT|TEA)]\s*\[Domain:[^\]]*]\s*\[Token:\s*([0-9a-fA-F]{8})]\s*\[Timestamp:\s*(\d+)]:\s?(.*)$""")

    /** A line of the log as an event; null for the others (the flush's own lines). */
    fun parse(line: String): Event? {
        val match = LINE.find(line) ?: return null
        val (token, at, text) = match.destructured
        return Event(at.toLongOrNull() ?: return null, token.toLong(16).toInt(), text.trim())
    }

    /** LTE: `stack_id`, the SIM slot, and `serv_plmn`. The same on the Exynos 5400 builds "c" and "i". */
    const val SETUP = 0xd8823f1e.toInt()
    const val SETUP_DONE = 0xeba7a230.toInt()
    /** … and `is_success`. */
    const val HANDOVER = 0x010e1dae
    /** … and `reest_reason` ([REASONS]), `rsrp` in dBm. */
    const val REESTABLISHMENT = 0x9becf25f.toInt()
    /** … and `reest_reason`. */
    const val REESTABLISHMENT_FAILED = 0x72fca901

    /** The kinds that tell of a connection's moments, as opposed to the periodic figures. */
    val MOMENTS = setOf(SETUP, SETUP_DONE, 0x10241337, HANDOVER, REESTABLISHMENT, REESTABLISHMENT_FAILED)

    /** Any other reason is no lost link: a failed handover, an integrity check. */
    private val REASONS = mapOf(4L to "RACH problem", 5L to "max RLC retransmissions", 6L to "T310 expired", 7L to "T312 expired")

    /** The event as the app names it when it reads the message itself; null for one that names none. */
    fun told(event: Event): Told? {
        val slot = event.number("stack_id")?.takeIf { it in 0..1 }?.toInt() ?: return null
        return when (event.token) {
            SETUP, SETUP_DONE -> Told(slot, "ERRC_Connection_Setup_OK", null)
            HANDOVER -> Told(slot, if ((event.number("is_success") ?: return null) != 0L) "LTE_Handover_Complete" else "LTE_Handover_Failure", null)
            REESTABLISHMENT -> {
                val level = event.number("rsrp")?.takeIf { it in -140..-20 }?.let { "$it dBm" }
                Told(slot, "LTE_Radio_Link_Failure", listOfNotNull(REASONS[event.number("reest_reason")], level).joinToString(" · ").ifEmpty { null })
            }
            REESTABLISHMENT_FAILED -> Told(slot, "ERRC_Reestablishment_Failure", REASONS[event.number("reest_reason")])
            else -> null
        }
    }
}
