package com.efira.app.modem.shizuku

import com.efira.app.modem.Rat
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Makes a SIM's modem search its network again, for a radio that looks at its locks only then (UNISOC): for [AWAY_MS] the SIM
 * is allowed a technology it is not on, so it leaves its cell, and then what it was allowed before. A second is enough: the
 * modem detaches within 0.1 s, and is on a cell of the lock 2 to 3 s after.
 *
 * [guard] puts the types back if the app is gone meanwhile; [shell] runs its scripts.
 */
internal class SearchAnew(
    private val radio: PhoneRadio,
    private val guard: (Sim) -> RadioGuard,
    private val shell: (String) -> String,
    private val log: (String) -> Unit = {},
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    /** False: the SIM was left as it is, as nothing could be put back afterwards. */
    suspend fun now(sim: Sim): Boolean {
        val guard = guard(sim)
        // Another change under way: the types now are not the person's.
        if (runCatching { shell(guard.busy()) }.getOrNull()?.trim() != RadioGuard.FREE) return false.also { log("SIM ${sim.number}: no new search, the network types are being changed") }
        val before = radio.typesFor(sim.subId, NetworkTypes.USER)?.takeIf { it > 0 } ?: return false
        val away = away(sim) ?: return false
        if (runCatching { shell(guard.arm(before)) }.isFailure) return false
        return withContext(NonCancellable) {
            val left = try {
                runCatching { radio.setTypes(sim.subId, away) }.getOrDefault(false).also { if (it) pause(AWAY_MS) }
            } finally {
                var back = false
                for (attempt in 1..BACK_TRIES) {
                    back = runCatching { radio.setTypes(sim.subId, before) }.getOrDefault(false) && radio.typesFor(sim.subId, NetworkTypes.USER) == before
                    if (back) break
                    pause(BACK_GAP_MS)
                }
                // Not back: the guard tries again when its time is up.
                if (back) runCatching { shell(guard.disarm()) } else log("SIM ${sim.number}: the network types were not put back yet")
            }
            log("SIM ${sim.number}: " + if (left) "sent to search its network again" else "the radio refused to search again")
            left
        }
    }

    /** A technology the modem has and the SIM is not on, the older ones first: their search is not mistaken for the lock's. */
    private fun away(sim: Sim): Long? {
        val on = radio.networkType(sim.subId) ?: 0
        val has = radio.typesOfModem(sim.slot)
        return listOf(Rat.GSM, Rat.WCDMA, Rat.NR).firstNotNullOfOrNull { rat ->
            NetworkTypes.mask(setOf(rat)).takeIf { it > 0 && !NetworkTypes.allows(it, on) && (has == null || NetworkTypes.has(has, rat)) }
        }
    }

    private companion object {
        const val AWAY_MS = 1_000L
        const val BACK_TRIES = 3
        const val BACK_GAP_MS = 400L
    }
}
