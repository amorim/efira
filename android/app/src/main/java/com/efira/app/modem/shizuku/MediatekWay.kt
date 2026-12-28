package com.efira.app.modem.shizuku

import com.efira.app.R
import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.Rat
import com.efira.app.modem.mtk.MediatekAt
import com.efira.app.modem.mtk.MediatekForcing
import com.efira.app.modem.mtk.TensorBands
import kotlinx.coroutines.delay

/**
 * Non-root forcing on MediaTek (Android 11+): the modem's own AT locks ([MediatekForcing]) sent through vendor
 * telephony ([OemAt]). Handles two quirks: a modem may keep some bands off on a network with no lock set (learnt per
 * network and hidden, or they would read as a lock), and a modem may lack a cell lock or not keep one (cells then go
 * through Android's radio interface, [SearchForcing], remembered per phone).
 */
internal class MediatekWay(
    /** Sends one AT command to a slot's modem side; returns the reply lines ([OemAt.send]). */
    private val at: (slot: Int, command: String) -> String,
    private val memory: Memory,
    private val model: String,
    private val searches: SearchForcing,
    private val restart: RadioRestart,
    private val log: (String) -> Unit = {},
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val modems = HashMap<Int, MediatekForcing>()

    /** The modem side of [slot] (from 0); its self-description is queried once. */
    fun modem(slot: Int): MediatekForcing = synchronized(modems) {
        modems.getOrPut(slot) { MediatekForcing(kept = WholeChannel(slot)) { line -> MediatekForcing.answerOf(line, at(slot, line)) } }
    }

    /** Of what [MediatekForcing] keeps, only the whole channel it locked outlives the process here. */
    private inner class WholeChannel(private val slot: Int) : TensorBands.Kept {
        private val values = HashMap<String, String>()
        override fun get(key: String): String? = if (key.endsWith(MediatekForcing.WHOLE_CHANNEL)) memory["mtkChannel.slot$slot"] else values[key]
        override fun set(key: String, value: String?) {
            when {
                key.endsWith(MediatekForcing.WHOLE_CHANNEL) -> memory["mtkChannel.slot$slot"] = value
                value == null -> values.remove(key)
                else -> values[key] = value
            }
        }
    }

    /** Sets the RATs by the modem's own command, besides or instead of Android's. */
    fun technologies(slot: Int, rats: Set<Rat>) = modem(slot).apply(ForcingCommand.Technologies(rats))

    private val ignoresKey get() = "mtkLockIgnored.$model"

    /** True when this phone locks cells through Android's radio: the modem refuses its own lock or didn't keep it. */
    fun locksThroughRadio(slot: Int): Boolean = memory[ignoresKey] != null || !modem(slot).cellLock().second

    // ── Bands a network keeps off ──

    private fun offKey(sim: Sim, plmn: String, family: BandFamily) = "mtkOff.sim${sim.number}.$plmn.${family.name.lowercase()}"
    private fun learningKey(sim: Sim, plmn: String, family: BandFamily) = "mtkLearning.sim${sim.number}.$plmn.${family.name.lowercase()}"

    /** Bands of [family] the modem keeps off on [plmn] by itself, as learnt so far. */
    fun keptOff(sim: Sim, plmn: String?, family: BandFamily): Set<Int> =
        plmn?.let { memory[offKey(sim, it, family)] }?.split(',')?.mapNotNull { it.toIntOrNull() }?.toSet().orEmpty()

    /**
     * On each reading, bands of an open family (released, not locked since) that the modem has but doesn't use are
     * recorded as kept off by the network. Some go off only a while after the release.
     */
    fun learn(sim: Sim, plmn: String?, hardware: Map<BandFamily, Set<Int>>, bands: Map<BandFamily, Set<Int>>) {
        plmn ?: return
        for ((family, has) in hardware) {
            if (memory[learningKey(sim, plmn, family)] == null) continue
            val on = bands[family]?.takeIf { it.isNotEmpty() } ?: continue
            val off = has - on
            if (off != keptOff(sim, plmn, family)) {
                log("on $plmn the modem keeps ${family.title} ${off.sorted()} off")
                memory[offKey(sim, plmn, family)] = off.sorted().joinToString(",").ifEmpty { null }
            }
        }
    }

    // ── Changes ──

    /** Locks [family] to [bands], or opens it to all the modem has when [bands] is null. */
    fun bands(sim: Sim, plmn: String?, family: BandFamily, bands: Set<Int>?): List<Remark> {
        val modem = modem(sim.slot)
        val has = modem.hardwareBands()[family].orEmpty()
        modem.apply(ForcingCommand.Bands(family, bands ?: has))
        val on = modem.bandsNow()?.get(family)
        if (bands == null) return listOfNotNull(opened(sim, plmn, family, has, on))
        // A lock ends learning on every network of the SIM, so it is never mistaken for bands a network keeps off.
        memory.keys().filter { it.startsWith("mtkLearning.sim${sim.number}.") && it.endsWith(".${family.name.lowercase()}") }.forEach { memory[it] = null }
        val missing = if (on == null) emptySet() else bands - on
        return listOfNotNull(Remark(R.string.shizuku_mtk_bands_off, missing.sorted().map { family.prefix + it }).takeIf { missing.isNotEmpty() })
    }

    private fun opened(sim: Sim, plmn: String?, family: BandFamily, has: Set<Int>, on: Set<Int>?): Remark? {
        plmn ?: return null
        memory[learningKey(sim, plmn, family)] = "1"
        on?.takeIf { it.isNotEmpty() } ?: return null
        val off = has - on
        val new = off - keptOff(sim, plmn, family)
        memory[offKey(sim, plmn, family)] = off.sorted().joinToString(",").ifEmpty { null }
        return Remark(R.string.shizuku_mtk_kept_off, new.sorted().map { family.prefix + it }).takeIf { new.isNotEmpty() }
    }

    /**
     * Locks an LTE or NR cell or channel. The modem's own lock holds one PCI; where it has none, or the lock doesn't
     * show after being set, an LTE channel is locked through Android's radio interface. MediaTek's radio takes no NR from
     * Android and drops the lock it holds before refusing, so NR has the modem's own lock alone: its refusal is the
     * answer, and says nothing about LTE.
     */
    suspend fun lockCell(sim: Sim, rat: Rat, channel: Int, pcis: List<Int>, band: Int, known: Map<Rat, List<Int>>): List<Remark> {
        suspend fun throughRadio() = searches.lockChannel(sim, rat, channel, band, pcis.isNotEmpty(), known)
        val nr = rat == Rat.NR
        if (!nr && locksThroughRadio(sim.slot)) return throughRadio()
        val modem = modem(sim.slot)
        modem.apply(if (nr) ForcingCommand.LockNrCell(channel, pcis.firstOrNull()) else ForcingCommand.LockCells(channel, pcis.take(1)))
        val act = if (nr) MediatekAt.ACT_NR else MediatekAt.ACT_LTE
        var held = modem.cellLock().first
        for (read in 1..READS_BACK) {
            if (held?.first == act && held.second == channel) break
            pause(READ_BACK_MS)
            held = modem.cellLock().first
        }
        if (nr) {
            if (held?.first != act || held.second != channel) {
                log("the modem took the NR lock on $channel and shows ${held ?: "none"}")
                // A lock of before that still stands is left alone.
                if (held == null) runCatching { modem.apply(ForcingCommand.ReleaseCells) }
                throw Refusal(Remark(R.string.shizuku_mtk_nr_not_held))
            }
            // The modem does keep its own lock: the next LTE one tries it again too.
            if (memory[ignoresKey] != null) memory[ignoresKey] = null
        }
        if (held == null) {
            log("the modem took its own cell lock and does not show it: from now on through Android's radio")
            memory[ignoresKey] = "1"
            runCatching { modem.apply(ForcingCommand.ReleaseCells) }
            return throughRadio()
        }
        restart.simRadio(sim)
        return if (pcis.size > 1) listOf(Remark(R.string.shizuku_mtk_one_pci, pcis.first())) else emptyList()
    }

    /** Locks a GSM or 3G cell or channel. Only the modem's own lock can; it searches for the cell itself. */
    fun lockOlderCell(sim: Sim, command: ForcingCommand.LockCellOf): List<Remark> {
        if (locksThroughRadio(sim.slot)) throw Refusal(Remark(R.string.shizuku_modem_only))
        modem(sim.slot).apply(command)
        return emptyList()
    }

    fun aggregation(sim: Sim, on: Boolean): List<Remark> {
        modem(sim.slot).apply(ForcingCommand.Aggregation(on))
        return emptyList()
    }

    suspend fun releaseCells(sim: Sim, known: Map<Rat, List<Int>>): List<Remark> {
        if (locksThroughRadio(sim.slot)) return searches.freeChannels(sim, known)
        modem(sim.slot).apply(ForcingCommand.ReleaseCells)
        restart.simRadio(sim)
        return emptyList()
    }

    /** Opens every band of every family and releases the cell lock. */
    suspend fun clear(sim: Sim, plmn: String?, known: Map<Rat, List<Int>>): List<Remark> {
        val modem = modem(sim.slot)
        val locked = modem.cellLock().first != null
        modem.openBands()
        modem.aggregationBack()
        val on = modem.bandsNow()
        val notes = modem.hardwareBands().mapNotNull { (family, has) -> opened(sim, plmn, family, has, on?.get(family)) }.toMutableList()
        if (locksThroughRadio(sim.slot)) {
            if (searches.kept(sim).all.isNotEmpty()) notes += searches.freeAll(sim, known) else searches.letGo(sim)
        } else {
            runCatching { modem.apply(ForcingCommand.ReleaseCells) }
            if (locked) restart.simRadio(sim)
        }
        // Give the modem's own cell lock another try after a clear: a firmware update, or a lock that was only slow to
        // show, would otherwise leave the phone on the fallback for good.
        if (memory[ignoresKey] != null) {
            log("forgotten that the modem did not keep its own cell lock: the next one tries it again")
            memory[ignoresKey] = null
        }
        return notes
    }

    /**
     * The modem's own cell lock as LTE and NR [CellLock]s (a GSM or 3G lock is neither; the modem's reading shows it);
     * null where cells are locked through Android's radio interface.
     */
    fun cells(slot: Int): Pair<List<CellLock>, List<CellLock>>? {
        val (held, has) = modem(slot).cellLock()
        if (!has || memory[ignoresKey] != null) return null
        val lock = held ?: return emptyList<CellLock>() to emptyList()
        val cell = listOf(CellLock(lock.second, lock.third.takeIf { it in 0 until NO_PCI } ?: -1))
        return when (lock.first) {
            MediatekAt.ACT_NR -> emptyList<CellLock>() to cell
            MediatekAt.ACT_LTE -> cell to emptyList()
            else -> emptyList<CellLock>() to emptyList()
        }
    }

    private companion object {
        /** How often, and how far apart, a lock not shown at once is read again. */
        const val READS_BACK = 5
        const val READ_BACK_MS = 200L

        /** The modem's "no PCI" value. */
        const val NO_PCI = 65535
    }
}
