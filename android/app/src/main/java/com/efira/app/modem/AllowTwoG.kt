package com.efira.app.modem

import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import com.efira.app.modem.qc.RootShell
import com.efira.app.modem.shizuku.Hidden
import com.efira.app.modem.shizuku.NetworkTypes
import java.util.concurrent.ConcurrentHashMap

/**
 * Android's per-SIM 2G switch (allowed network types, reason ALLOW_2G; Android 12+). When it is off, telephony keeps
 * GSM out of the modem, so a missing GSM is the phone's setting, not a lock. Read as the shell user (`su 2000`; apps
 * may not call it) and only when GSM is missing. Cached while the modem holds the same technologies: switching 2G back
 * on restores GSM, which changes them anyway.
 */
internal class AllowTwoG(private val context: Context) {
    /** Per subscription: the technologies held when asked, and the answer (false when unknown). */
    private val known = ConcurrentHashMap<Int, Pair<Set<Rat>, Boolean>>()

    /** Whether Android keeps 2G off for the SIM in [slot] (0-based), whose modem side holds [technologies]. Blocks. */
    fun off(slot: Int, technologies: Set<Rat>): Boolean {
        if (Rat.GSM in technologies || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val subscription = SimSlots.subscription(context.getSystemService(SubscriptionManager::class.java), slot) ?: return false
        known[subscription]?.let { (held, off) -> if (held == technologies) return off }
        // Cached whatever the result: each read holds up the page.
        val off = runCatching { offIn(RootShell.runAsShellUser("service call phone ${Hidden.number(TELEPHONY, CALL)} i32 $subscription i32 ${NetworkTypes.ALLOW_2G}", WAIT_MS)) }.getOrNull() == true
        known[subscription] = technologies to off
        return off
    }

    companion object {
        private const val TELEPHONY = "com.android.internal.telephony.ITelephony"
        private const val CALL = "getAllowedNetworkTypesForReason"
        private const val WAIT_MS = 5_000L

        /**
         * Parses `service call phone` output of [CALL] for ALLOW_2G: true when the mask excludes GSM; null when it is
         * not a mask (exception, no reply). An empty mask means no restriction.
         */
        internal fun offIn(out: String): Boolean? {
            val words = SimControl.parcelWords(out) ?: return null
            if (words.size < 3 || words[0] != 0) return null
            val mask = (words[1].toLong() and 0xFFFFFFFFL) or (words[2].toLong() shl 32)
            return mask != 0L && !NetworkTypes.has(mask, Rat.GSM)
        }
    }
}
