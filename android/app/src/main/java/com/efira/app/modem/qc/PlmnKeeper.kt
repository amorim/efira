package com.efira.app.modem.qc

import android.content.Context
import android.os.SystemClock
import com.efira.app.modem.PlmnLock
import java.util.concurrent.ConcurrentHashMap

/**
 * The PLMN lock the app set per SIM (0-based slot), kept so it can be restored: a Qualcomm modem forgets the locked
 * network on a radio restart (airplane mode, low power) and keeps only "manual". Seen on an X52: TLV 0x1B gone
 * and the SIM back home within seconds while Android still said manual. Cleared when the app releases the lock.
 */
class PlmnLockMemory(context: Context) {
    private val prefs = context.getSharedPreferences("forcing_plmn", Context.MODE_PRIVATE)

    /** The lock the app set on the SIM and has not released; null if none. */
    fun get(slot: Int): PlmnLock? = prefs.getString(key(slot), null)?.let(PlmnLock::parse)

    /** Noted before the modem is asked for the lock, so [age] counts from then. */
    fun set(slot: Int, lock: PlmnLock?) {
        if (lock == null) setAt.remove(slot) else setAt[slot] = SystemClock.elapsedRealtime()
        prefs.edit().apply { if (lock == null) remove(key(slot)) else putString(key(slot), lock.toString()) }.apply()
    }

    /** How long ago the lock was set, ms; null for one from an earlier run of the app. */
    fun age(slot: Int): Long? = setAt[slot]?.let { SystemClock.elapsedRealtime() - it }

    private fun key(slot: Int) = "slot$slot"

    private companion object {
        /** Shared by the forcing, which sets a lock, and the reading, which checks it. */
        val setAt = ConcurrentHashMap<Int, Long>()
    }
}

/** Checks whether the modem still holds the app's PLMN lock, from its system selection preference (NAS GET 0x0034). */
object PlmnKeeper {
    enum class Held {
        /** The locked network is the one the app set. */
        KEPT,

        /** Manual without a network: the modem forgot it (radio restart). The app restores it. */
        FORGOTTEN,

        /** Automatic selection or another network: changed by someone else, unless the lock is new ([gone]). */
        CHANGED,

        /** The answer shows neither. */
        UNKNOWN,
    }

    /**
     * Whether the app drops its lock: the modem holds something else ([CHANGED][Held.CHANGED]) and the lock is not one
     * just set ([age], ms), which the modem may not have been asked for yet.
     */
    fun gone(held: Held, age: Long?): Boolean = held == Held.CHANGED && (age == null || age >= NEW_MS)

    /** Longer than a lock takes to reach the modem, with the retries of a busy one. */
    const val NEW_MS = 60_000L

    /**
     * TLV 0x16 is the selection mode (GET: one byte, 0 automatic, 1 manual; SET: five bytes, with the network).
     * TLV 0x1B is the network held for manual selection (MCC, MNC, three-digit MNC flag).
     */
    fun held(lock: PlmnLock, answer: QmiReply): Held {
        if (!answer.ok) return Held.UNKNOWN
        val mode = answer.value(0x16)?.firstOrNull()?.toInt()?.and(0xFF) ?: return Held.UNKNOWN
        if (mode != 1) return Held.CHANGED
        val network = answer.value(0x1B)?.takeIf { it.size >= 4 } ?: return Held.FORGOTTEN
        val mcc = (network[0].toInt() and 0xFF) or ((network[1].toInt() and 0xFF) shl 8)
        val mnc = (network[2].toInt() and 0xFF) or ((network[3].toInt() and 0xFF) shl 8)
        return if (mcc == lock.mcc && mnc == lock.mnc) Held.KEPT else Held.CHANGED
    }
}
