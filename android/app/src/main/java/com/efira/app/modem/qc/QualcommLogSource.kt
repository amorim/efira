package com.efira.app.modem.qc

import android.content.Context
import android.os.SystemClock
import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.sec.ShannonSource
import com.efira.app.modem.shizuku.SamsungSilentLog
import com.efira.app.modem.shizuku.ShellHelper
import com.efira.app.modem.shizuku.SilentLogFollow
import com.efira.app.modem.shizuku.SilentLogSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * A Qualcomm modem of a Samsung phone without root: its DIAG log out of the QDSS trace or QMDL stream Samsung's Silent log
 * records, read by modemd/efira-qlogd.c as the shell user with the readers of the root helper. The figures, signalling, combinations and
 * raw stream are the root helper's; there is no QMI, so the cells are built from the figures ([IphoneTrace.sim]) and named
 * by Android's reading. The log comes every 0.3 to 1 s, one or two seconds after the modem wrote it.
 */
class QualcommLogSource internal constructor(
    private val helper: HelperLink,
    private val rawDiag: () -> Int,
    private val intervalMs: () -> Long,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    stopLogger: () -> Unit = {},
) : SilentLogSource {
    /** [arguments]: whose files the helper reads; by default Samsung's logger's, which it also starts and stops. [stopLogger]: how the app does, once Shizuku is gone. */
    constructor(
        context: Context, rawDiag: () -> Int, intervalMs: () -> Long, arguments: List<String> = listOf("-follow", SamsungSilentLog.FOLDER),
        stopLogger: () -> Unit = { SamsungSilentLog.stop(context) },
    ) : this(
        ShellHelper(context, asset = "modem/efira-qlogd", process = "efira-qlogd", version = HELPER_VERSION, arguments = { arguments }),
        rawDiag, intervalMs, stopLogger = stopLogger,
    )

    @Volatile
    override var onLogs: ((List<QcLogRaw>) -> Unit)? = null

    @Volatile
    override var onDiag: ((com.efira.app.modem.log.DiagRecord) -> Unit)? = null

    /** Each answer about the first SIM, with how the log moves on in it. */
    @Volatile
    internal var onStats: ((JSONObject) -> Unit)? = null

    /** A new helper began: it counts its logs from nothing. */
    @Volatile
    internal var onFresh: (() -> Unit)? = null

    private val silentLog = SilentLogFollow(helper, ::fresh, stopLogger, clock, ::round)
    override val logState: StateFlow<SamsungSilentLog.State> get() = silentLog.state
    override val readsLog: Boolean get() = silentLog.reads
    override val redial: StateFlow<Boolean> get() = silentLog.redial
    override val records: Boolean get() = silentLog.records

    private val rawStream = RawStream(com.efira.app.modem.log.DiagRecord.QUALCOMM)
    private val combos = ComboDrain { since -> helper.request(JSONObject().put("cmd", "combos").put("since", since)) }
    private var signallingSince = 0L

    /** The last figures of each SIM, and the reading made of them: between two pieces of the log they stand. */
    private val figures = arrayOfNulls<String>(SIMS)
    private var shown: Reading.Cells? = null
    private var roundAt = 0L
    private val names = CellNames()

    override fun overShell(base: Flow<Reading>, allowed: () -> Boolean, wanted: () -> Boolean): Flow<Reading> = silentLog.over(base, allowed, wanted)

    override fun startLogAgain() = silentLog.startAgain()

    override fun shutdown() {
        Thread { runCatching { helper.stop() } }.start()
    }

    override fun raws(): String? = if (readsLog) runCatching { helper.request(JSONObject().put("cmd", "raws")).toString() }.getOrNull() else null

    private fun fresh() {
        signallingSince = 0
        combos.forget()
        figures.fill(null)
        shown = null
        roundAt = 0
        names.clear()
        onFresh?.invoke()
    }

    /** One reading of both SIMs, [intervalMs] after the last; null while the log has nothing to show. */
    internal fun round(phone: Reading?): Reading? {
        val left = roundAt + intervalMs() - clock()
        if (roundAt > 0 && left > 0) Thread.sleep(left)
        var now = 0L
        var moved = false
        for (sim in 1..SIMS) {
            // The first waits for the log to move on, and with it the second.
            val reply = helper.request(JSONObject().put("cmd", "stats").put("sim", sim).put("wait", if (sim == 1) WAIT_MS else 0))
            if (sim == 1) {
                onStats?.invoke(reply)
                if (!silentLog.follows(reply)) return null
                // The logger is on, and nothing has come of it yet.
                if (reply.optLong("logs") == 0L) {
                    silentLog.told(SamsungSilentLog.State.Starting)
                    return null
                }
                roundAt = clock()
                now = reply.optLong("now")
            }
            if (reply.optBoolean("same")) continue
            figures[sim - 1] = reply.toString()
            moved = true
        }
        // Signalling first: the session names the reading's cells by it.
        signalling()
        if (!moved) return shown?.copy(held = true)
        return reading(now, figures.map { it }, (phone as? Reading.Cells)?.snapshot, names).also { shown = it }
    }

    private fun signalling() {
        val listener = onLogs ?: return
        val drained = SignallingDrain.drain(signallingSince, SIGNALLING_REPLIES) { since -> helper.request(JSONObject().put("cmd", "l3").put("since", since)) } ?: return
        signallingSince = drained.last
        if (drained.overwritten > 0) ModemJournal.add("Signalling: ${drained.overwritten} logs written over in the helper before they were read")
        if (drained.logs.isNotEmpty()) listener(drained.logs)
        combos.drain(System.currentTimeMillis()).takeIf { it.isNotEmpty() }?.let(listener)
        val level = rawDiag()
        rawStream.pull(helper, level > 0, all = level >= 2, sink = onDiag)
    }

    companion object {
        /** modemd/efira-qlogd.c's LOG_VERSION and the DIAG helper's, whose readers it has. */
        const val LOG_VERSION = "12"
        const val HELPER_VERSION = LOG_VERSION + "/" + DIAG_HELPER_VERSION

        /** The files in [folder] are read, whoever writes them; the app is called when the helper is gone ([com.efira.app.modem.moto.MotoLogEnd]). */
        internal fun watching(context: Context, folder: String) =
            listOf("-follow", folder, "-watch", "-gone", "${context.packageName}/${com.efira.app.modem.moto.MotoLogEnd::class.java.name}")

        private const val SIMS = 2

        /** The helper's whole ring of signalling (its L3_RING): a piece of the log can bring hundreds of messages at once. */
        private const val SIGNALLING_REPLIES = 1024 / SignallingDrain.PER_REPLY + 1

        /** Longest wait for the log's next piece: it comes every 0.3–1 s, on 2G in idle every 5 s. */
        private const val WAIT_MS = 700

        /**
         * The reading at [at] of the SIMs' [figures] ("stats" replies, by slot), with the names of [phone], Android's own
         * reading: the SIMs it lists, and those of them the modem has no cell for as it has them. Null when the modem has
         * none for any. [names]: what the readings before it called the cells.
         */
        internal fun reading(at: Long, figures: List<String?>, phone: RadioSnapshot?, names: CellNames = CellNames()): Reading.Cells? {
            val stats = HashMap<Int, String>()
            val modem = HashMap<Int, SimRadio>()
            for ((slot, json) in figures.withIndex()) {
                val served = IphoneTrace.served(json ?: continue)
                val parsed = runCatching { DiagStats.parse(JSONObject(served)) }.getOrNull() ?: continue
                modem[slot] = IphoneTrace.sim(slot, parsed, emptyMap()) ?: continue
                stats[slot] = served
            }
            val listed = phone?.sims.orEmpty().filter { it.slot in figures.indices }
            val sims = ShannonSource.shownSlots(listed.map { it.slot }, modem.keys).mapNotNull { slot ->
                val card = listed.firstOrNull { it.slot == slot }
                modem[slot]?.let { if (card == null) it else named(it, card, names) } ?: card
            }
            names.keep(sims.filter { it.slot in modem })
            if (sims.none { it.slot in modem }) return null
            return Reading.Cells(RadioSnapshot(SourceKind.QUALCOMM, at, sims), stats = stats.filterKeys { slot -> sims.any { it.slot == slot } })
        }

        /** An LTE cell the log has not told the width of yet (it does as the modem camps on it, not after) with Android's, and the RSSI by it. */
        private fun widened(cell: RadioCell, phone: SimRadio): RadioCell {
            if (cell.rat != Rat.LTE || cell.bandwidthKhz != null || cell.arfcn == null || cell.pci == null) return cell
            val width = phone.cells.firstOrNull { it.rat == Rat.LTE && it.arfcn == cell.arfcn && it.pci == cell.pci }?.bandwidthKhz ?: return cell
            return cell.copy(bandwidthKhz = width, rssi = cell.rssi ?: com.efira.app.modem.rssiOf(cell.rsrp, cell.rsrq, width / 1000.0))
        }

        /** [sim] with the SIM's names and the identities Android gives its cells, or last gave: of the same channel and PCI alone. */
        private fun named(sim: SimRadio, phone: SimRadio, names: CellNames): SimRadio = sim.copy(
            subscriptionId = phone.subscriptionId, carrier = phone.carrier, limited = phone.limited,
            cells = sim.cells.map { widened(it, phone) }.map { cell ->
                val same = phone.cells.firstOrNull { it.cellId != null && it.rat == cell.rat && it.arfcn == cell.arfcn && it.pci == cell.pci }
                    ?: names.of(sim.slot, cell)
                if (cell.cellId != null || cell.arfcn == null || cell.pci == null || same == null) cell
                else cell.copy(mcc = same.mcc, mnc = same.mnc, tac = same.tac, cellId = same.cellId)
            },
        )
    }
}

/**
 * The identities of the cells in use, for as long as each stays in use: after a radio link failure Android has no cell for a
 * few seconds, while the modem is on the same one. A cell that leaves the reading is forgotten: its PCI may next be another's.
 */
internal class CellNames {
    private data class Key(val slot: Int, val rat: Rat, val arfcn: Int?, val pci: Int?)

    private var known = emptyMap<Key, RadioCell>()

    fun of(slot: Int, cell: RadioCell): RadioCell? = known[Key(slot, cell.rat, cell.arfcn, cell.pci)]

    /** The [sims] of the reading just made. */
    fun keep(sims: List<SimRadio>) {
        known = sims.flatMap { sim ->
            sim.cells.filter { it.cellId != null && it.role != CellRole.NEIGHBOUR }.map { Key(sim.slot, it.rat, it.arfcn, it.pci) to it }
        }.toMap()
    }

    fun clear() {
        known = emptyMap()
    }
}
