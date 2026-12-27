package com.efira.app.modem.qc

import android.content.Context
import androidx.core.content.edit
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.ForcingResult
import com.efira.app.modem.OlderLockRules
import com.efira.app.modem.Rat

/**
 * A GSM or 3G lock with the SIM's technologies around it: on a Qualcomm modem, and through Android's radio interface. The
 * modem keeps to the locked channel only while it is on that technology, so the SIM is held to it alone, and gets its
 * technologies back with the release.
 * [carry] carries out one command (null reads).
 *
 * The order depends on how the modem takes the lock. A GSM lock is read while the SIM is on GSM: technologies first. A
 * lock that restarts the modem ([OlderLockRules.restart]) goes first: an X52 with a 3G lock holds itself to 3G from its
 * start and refuses any other choice, so there may be nothing left to set. Otherwise [settle] waits until the SIM is up
 * again, as a phone's system may then put its own network types back (MIUI does) over ones set earlier.
 */
internal class OlderLockSteps(private val memory: Memory, private val settle: suspend () -> Unit = {}, private val carry: suspend (ForcingCommand?) -> ForcingResult) {
    /** The technologies a lock took away: empty means all the phone allows. */
    interface Memory {
        fun get(): Set<Rat>?
        fun set(technologies: Set<Rat>?)

        /** NR is missing from them by the phone's own doing ([Forcing.technologiesByPhone]). */
        var byPhone: Boolean

        /** The technology a [search] holds the SIM to; null when none is under way. */
        var searching: Rat?
    }

    suspend fun lock(command: ForcingCommand.LockCellOf, known: Forcing?): ForcingResult {
        val before = known ?: carry(null).let { it.state ?: return it }
        val narrow = !before.on(command.rat)
        fun note() {
            if (narrow) noteTypes(before)
        }
        if (command.rat in before.older.restart) {
            val locked = carry(command)
            if (locked.error != null) return locked
            note()
            return hold(command.rat, locked, restarted = true)
        }
        if (narrow) {
            val narrowed = carry(ForcingCommand.Technologies(setOf(command.rat)))
            if (narrowed.error != null) return narrowed
            note()
        }
        val locked = carry(command)
        if (locked.error == null) return hold(command.rat, locked)
        if (!narrow) return locked
        // The lock was refused: the SIM isn't left on the older technology for nothing.
        val back = restore(locked.state ?: before) ?: return locked
        return ForcingResult(back.state ?: locked.state, locked.error, locked.note)
    }

    /**
     * Holds the SIM to [rat] while [listen] hears its cells, then carries out the lock it returns; without one, or if it
     * is refused, the SIM gets its technologies back. Must run to its end: only the app's own end cuts it off, and then
     * [undoSearch] gives them back.
     */
    suspend fun search(rat: Rat, known: Forcing?, listen: suspend () -> ForcingCommand.LockCellOf?): ForcingResult {
        val before = known ?: carry(null).let { it.state ?: return it }
        if (before.on(rat)) return listen()?.let { lock(it, before) } ?: ForcingResult(before, null)
        // Noted before the change, as the app may end during it.
        noteTypes(before)
        memory.searching = rat
        val narrowed = carry(ForcingCommand.Technologies(setOf(rat)))
        if (narrowed.error != null) {
            if (narrowed.state?.on(rat) == false) {
                memory.searching = null
                memory.set(null)
                return narrowed
            }
            return ForcingResult(endSearch(narrowed.state ?: before).state ?: narrowed.state, narrowed.error, narrowed.note)
        }
        val locked = listen()?.let { carry(it) }
        if (locked != null && locked.error == null) {
            memory.searching = null
            return hold(rat, locked)
        }
        val back = endSearch(locked?.state ?: narrowed.state ?: before)
        return ForcingResult(back.state ?: locked?.state ?: narrowed.state, locked?.error ?: back.error, locked?.note ?: back.note)
    }

    /** Gives back what a [search] cut off by the app's end took away; null when there was none, or nothing to give back. */
    suspend fun undoSearch(): ForcingResult? {
        val rat = memory.searching ?: return null
        val now = carry(null).let { it.state ?: return it }
        // Other technologies since are the user's own choice; a lock that did take gives them back with its release.
        if (!now.on(rat) || !now.cells(rat).isNullOrEmpty()) {
            memory.searching = null
            if (!now.on(rat)) memory.set(null)
            return null
        }
        return endSearch(now)
    }

    /** The technologies back after a search; still noted for [undoSearch] when that fails. */
    private suspend fun endSearch(now: Forcing): ForcingResult {
        val kept = memory.get()
        val back = restore(now) ?: ForcingResult(now, null)
        if (back.error == null) memory.searching = null else memory.set(kept)
        return back
    }

    /** Notes what a lock or a search takes from the SIM; over another such lock what was there before the first one stays. */
    private fun noteTypes(before: Forcing) {
        if (memory.get() != null) return
        memory.set(if (before.technologies.containsAll(before.openTechnologies)) emptySet() else before.technologies intersect before.available)
        memory.byPhone = before.technologiesByPhone
    }

    suspend fun release(command: ForcingCommand.ReleaseCellOf): ForcingResult {
        val released = carry(command)
        val now = released.state
        if (released.error != null || now == null) return released
        // Technologies changed since the lock are the user's own choice, kept.
        if (!now.on(command.rat)) {
            memory.set(null)
            return released
        }
        if (command.rat in now.older.restart) settle()
        val back = restore(now) ?: return released
        return ForcingResult(back.state ?: now, back.error, back.note ?: released.note)
    }

    private fun Forcing.on(rat: Rat): Boolean = (technologies intersect available) == setOf(rat)

    /** Holds the SIM to [rat] after a lock that [locked], unless it is held already. */
    private suspend fun hold(rat: Rat, locked: ForcingResult, restarted: Boolean = false): ForcingResult {
        val now = locked.state ?: return locked
        if (now.on(rat)) return locked
        if (restarted) settle()
        val held = carry(ForcingCommand.Technologies(setOf(rat)))
        return ForcingResult(held.state ?: now, held.error, held.note ?: locked.note)
    }

    private suspend fun restore(now: Forcing): ForcingResult? {
        val back = memory.get() ?: return null
        memory.set(null)
        return carry(ForcingCommand.Technologies(back.ifEmpty { now.openTechnologies }, memory.byPhone && back.isNotEmpty()))
    }
}

/** [OlderLockSteps.Memory] of a SIM (slot from 0), kept over the app's restarts. */
internal class OlderTypeMemory(context: Context, private val slot: Int) : OlderLockSteps.Memory {
    private val prefs = context.getSharedPreferences("forcing_older_types", Context.MODE_PRIVATE)

    override fun get(): Set<Rat>? =
        prefs.getString("slot$slot", null)?.split(',')?.mapNotNull { name -> Rat.entries.firstOrNull { it.name == name } }?.toSet()

    override fun set(technologies: Set<Rat>?) {
        prefs.edit().apply { if (technologies == null) remove("slot$slot") else putString("slot$slot", technologies.joinToString(",") { it.name }) }.apply()
    }

    override var byPhone: Boolean
        get() = prefs.getBoolean("byphone$slot", false)
        set(value) = prefs.edit { if (value) putBoolean("byphone$slot", true) else remove("byphone$slot") }

    override var searching: Rat?
        get() = prefs.getString("search$slot", null)?.let { name -> Rat.entries.firstOrNull { it.name == name } }
        set(value) {
            // Written at once: it is there for a process that ends without warning.
            prefs.edit(commit = true) { if (value == null) remove("search$slot") else putString("search$slot", value.name) }
        }
}
