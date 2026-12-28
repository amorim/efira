package com.efira.app.modem.shizuku

import android.os.Build
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.SourceTotals
import com.efira.app.modem.qc.orNone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Motorola's telephony service read live as the shell user (Shizuku): the state of the LTE RRC connection, the LTE
 * transmit power ([MotoLte]) and a call's codec. Each SIM served on LTE is asked every [POLL_MS], one call at a time;
 * Motorola's own engineering menu asks every 5 s. A figure goes to the SIM only while its serving cell is the one the
 * figure names (the downlink EARFCN), and for [FRESH_MS]; it goes in as partial diagnostics, beside another source's.
 *
 * The power's unit is not settled: Motorola's menus take the same number for dBm in one place and for tenths in another.
 * More than [MOST_DBM] can only be tenths; until such a figure comes, the power is kept for the archive and not shown.
 * An idle SIM's is left out in any case: it sends nothing, and the service still answers with a figure.
 *
 * Only while the modem's log is not read ([logRead]): that has all of it and more.
 */
internal class ShellMoto(
    private val service: MotoLteSource,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The slots a call is on. */
    private val calling: () -> Set<Int> = { emptySet() },
    private val logRead: () -> Boolean = { false },
) {
    private data class Served(val subId: Int, val earfcn: Int, val rsrp: Double?)

    private data class Taken(val earfcn: Int, val power: Int?, val rrc: String?, val at: Long)

    /** By slot: the SIM's subscription, serving EARFCN and level, as the readings last had them. */
    private val served = ConcurrentHashMap<Int, Served>()
    private val taken = ConcurrentHashMap<Int, Taken>()
    private val spoken = ConcurrentHashMap<Int, Pair<String, Long>>()

    /** By slot: the SIM's subscription. */
    private val subscriptions = ConcurrentHashMap<Int, Int>()

    /** The power has been more than dBm could be. */
    @Volatile
    private var tenths = false

    private val asked = ArrayDeque<String>()

    /** One-line status for the debug archive; null before the first try. */
    @Volatile
    var status: String? = null
        private set

    /** Notes which SIMs are served on LTE, and on which channel. */
    fun observe(reading: Reading.Cells) {
        for (sim in reading.snapshot.sims) {
            if (sim.subscriptionId >= 0) subscriptions[sim.slot] = sim.subscriptionId else subscriptions.remove(sim.slot)
            val cell = sim.primary?.takeIf { it.rat == Rat.LTE }
            val earfcn = cell?.arfcn
            if (earfcn == null || sim.subscriptionId < 0) {
                served.remove(sim.slot)
                taken.remove(sim.slot)
            } else {
                served[sim.slot] = Served(sim.subscriptionId, earfcn, cell.rsrp)
            }
        }
    }

    /** Calls in a row that gave nothing. */
    private var refused = 0

    /** Asks until cancelled; returns at once where the service can't be reached, or once it keeps refusing. */
    suspend fun run() {
        val problem = withContext(Dispatchers.IO) { service.reach() }
        if (problem != null) {
            say("Motorola: its telephony service is not read, $problem")
            return
        }
        try {
            while (currentCoroutineContext().isActive && (logRead() || withContext(Dispatchers.IO) { round() })) delay(POLL_MS)
        } finally {
            taken.clear()
            spoken.clear()
        }
    }

    /** Asks once for each SIM served on LTE; false once the service has given nothing [GIVE_UP] times in a row. */
    internal fun round(): Boolean {
        val talking = calling()
        for (slot in talking) subscriptions[slot]?.let { subId -> service.speechCodec(subId)?.let { spoken[slot] = it to clock() } }
        for ((slot, now) in served) {
            val (lte, why) = service.lteData(now.subId)
            val rrc = service.lteRrcState(now.subId)
            if (lte == null && rrc != null) {
                refused = 0
                keep("${time()} SIM ${slot + 1} EARFCN ${now.earfcn}, RSRP ${now.rsrp ?: "–"}: RRC $rrc, no LTE data, ${why ?: "nothing"}")
                taken[slot] = Taken(now.earfcn, null, rrc, clock())
                say("Motorola: its telephony service gives the RRC state")
                continue
            }
            if (lte == null) {
                taken.remove(slot)
                if (++refused >= GIVE_UP) {
                    say("Motorola: its telephony service gives no LTE data, ${why ?: "nothing"}")
                    return false
                }
                continue
            }
            refused = 0
            keep("${time()} SIM ${slot + 1} EARFCN ${lte.dlChannel}, RSRP ${now.rsrp ?: "–"}: RRC ${rrc ?: "–"}, txPower ${lte.txPower ?: "–"}")
            // Measured for another cell than the SIM is on now (a handover between the two): not taken.
            if (lte.dlChannel != served[slot]?.earfcn) {
                taken.remove(slot)
                continue
            }
            if (rrc == MotorolaService.CONNECTED && (lte.txPower ?: 0) > MOST_DBM) tenths = true
            taken[slot] = Taken(lte.dlChannel, lte.txPower.takeIf { rrc != MotorolaService.IDLE }, rrc, clock())
            say("Motorola: its telephony service gives the RRC state and LTE transmit power" + if (tenths) ", in tenths of dBm" else ", its unit not known yet")
        }
        return true
    }

    /** A figure taken while the reading of [now] was made is the newer of the two, and fresh. */
    fun hasFresh(now: Long = clock()): Boolean = taken.values.any { now - it.at <= FRESH_MS } || spoken.values.any { now - it.second <= FRESH_MS }

    /** [reading] with what is fresh, where the SIM's serving cell is the one asked for. */
    fun apply(reading: Reading.Cells): Reading.Cells {
        val now = reading.snapshot.takenAt
        val sims = reading.snapshot.sims.map { with(it, now) }
        return if (sims.indices.all { sims[it] === reading.snapshot.sims[it] }) reading else reading.copy(snapshot = reading.snapshot.copy(sims = sims))
    }

    private fun with(sim: SimRadio, now: Long): SimRadio {
        val before = sim.diag
        if (before?.ratesMeasured == true) return sim
        val figure = taken[sim.slot]?.takeIf { now - it.at <= FRESH_MS && sim.primary?.rat == Rat.LTE && sim.primary?.arfcn == it.earfcn }
        val codec = spoken[sim.slot]?.takeIf { now - it.second <= FRESH_MS }?.first
        val power = figure?.power?.takeIf { tenths }?.let { it / 10.0 }?.takeIf { it in TX_DBM }
        val own = before ?: DiagStats(1_000L, emptyList(), ratesMeasured = false)
        val totals = own.totals ?: SourceTotals()
        val filled = own.copy(
            totals = totals.copy(lteTxPower = totals.lteTxPower ?: power).orNone(),
            lteRrcState = own.lteRrcState ?: figure?.rrc,
            speech = own.speech ?: codec?.let { SpeechCodecs(it, it) },
        )
        return if (filled == own) sim else sim.copy(diag = filled)
    }

    /** What was asked lately, for the debug archive. */
    fun report(): String = buildString {
        appendLine(status ?: "Motorola: its telephony service is not asked")
        appendLine("Power in tenths of dBm: ${if (tenths) "yes" else "not known"}")
        synchronized(asked) { asked.toList() }.forEach { appendLine("  $it") }
    }

    fun stop() {
        served.clear()
        taken.clear()
        spoken.clear()
        service.close()
    }

    private fun keep(line: String) = synchronized(asked) {
        asked.addLast(line)
        while (asked.size > KEPT) asked.removeFirst()
    }

    private fun time(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(clock()))

    private fun say(line: String) {
        if (line == status) return
        status = line
        ModemJournal.add(line)
    }

    companion object {
        const val POLL_MS = 2_000L
        const val FRESH_MS = 5_000L

        /** Calls in a row that give nothing before the reader stops for this watch. */
        const val GIVE_UP = 5

        /** Lines kept for the archive: ten minutes of two SIMs. */
        private const val KEPT = 600

        /** What an LTE phone transmits at, dBm: from the lowest it may be told to use to a high-power class's. */
        const val MOST_DBM = 33
        private val TX_DBM = -50.0..MOST_DBM.toDouble()

        fun likely(): Boolean = Build.MANUFACTURER.equals("motorola", ignoreCase = true) || Build.BRAND.equals("motorola", ignoreCase = true)
    }
}
