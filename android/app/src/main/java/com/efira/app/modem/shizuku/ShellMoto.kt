package com.efira.app.modem.shizuku

import android.os.Build
import com.efira.app.modem.CallLink
import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NetworkMode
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
 * The modem's reports the service passes on ([MotoReport]) are heard as well: NR's transmit power, RRC state, carrier and
 * beam go to the SIM, a call's round trip too, and what happened goes to [onEvent].
 */
internal class ShellMoto(
    private val service: MotoLteSource,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The slots a call is on. */
    private val calling: () -> Set<Int> = { emptySet() },
    /** Slot (from 0), time, title and detail of an event reported. */
    private val onEvent: (Int, Long, String, String?) -> Unit = { _, _, _, _ -> },
) {
    /** The last of each NR report, and when; the beam with the PCI it was reported on. */
    private class Nr(
        val power: Pair<Int, Long>? = null, val state: MotoReport.NrState? = null, val beam: Pair<Int, Int?>? = null, val rtcp: Pair<MotoReport.Rtcp, Long>? = null,
    ) {
        fun with(power: Pair<Int, Long>? = this.power, state: MotoReport.NrState? = this.state, beam: Pair<Int, Int?>? = this.beam, rtcp: Pair<MotoReport.Rtcp, Long>? = this.rtcp) =
            Nr(power, state, beam, rtcp)
    }

    private val nr = ConcurrentHashMap<Int, Nr>()

    /** By slot: the PCI of the NR cell the readings last had. */
    private val nrPci = ConcurrentHashMap<Int, Int>()

    private data class Served(val subId: Int, val earfcn: Int, val rsrp: Double?)

    private data class Taken(val earfcn: Int, val power: Int?, val rrc: String?, val at: Long)

    /** By slot: the SIM's subscription, serving EARFCN and level, as the readings last had them. */
    private val served = ConcurrentHashMap<Int, Served>()
    private val taken = ConcurrentHashMap<Int, Taken>()
    private val spoken = ConcurrentHashMap<Int, Pair<String, Long>>()

    /** By slot: the subscription whose NR reports are heard. */
    private val subscriptions = ConcurrentHashMap<Int, Int>()
    private val heard = HashMap<Int, Pair<Int, AutoCloseable?>>()

    /** The power has been more than dBm could be. */
    @Volatile
    private var tenths = false

    private val asked = ArrayDeque<String>()
    private val events = ArrayDeque<String>()

    /** One-line status for the debug archive; null before the first try. */
    @Volatile
    var status: String? = null
        private set

    /** Notes which SIMs are served on LTE, and on which channel. */
    fun observe(reading: Reading.Cells) {
        for (sim in reading.snapshot.sims) {
            if (sim.subscriptionId >= 0) subscriptions[sim.slot] = sim.subscriptionId else subscriptions.remove(sim.slot)
            val pci = nrCell(sim)?.let { sim.cells[it].pci }
            if (pci == null) nrPci.remove(sim.slot) else nrPci[sim.slot] = pci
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
            while (currentCoroutineContext().isActive && withContext(Dispatchers.IO) { listen(); round() }) delay(POLL_MS)
        } finally {
            taken.clear()
            spoken.clear()
        }
    }

    /** Hears the reports for each SIM: once per subscription, whatever comes of it. */
    internal fun listen() = synchronized(heard) {
        for ((slot, subId) in subscriptions) {
            if (heard[slot]?.first == subId) continue
            heard.remove(slot)?.second?.let { runCatching { it.close() } }
            nr.remove(slot)
            val open = runCatching { service.listen(subId) { event, value -> reported(slot, event, value) } }
            heard[slot] = subId to open.getOrNull()
            val how = open.exceptionOrNull()?.let { "refused, ${it.javaClass.simpleName}: ${it.message}" } ?: if (open.getOrNull() == null) "none here" else "heard"
            keep(events, "${time()} SIM ${slot + 1} reports: $how")
        }
    }

    private fun reported(slot: Int, event: String, value: Any?) {
        val now = clock()
        val report = MotoReport.of(event, value)
        // A SIP message's parcel holds the parties' numbers: only what is read of it is kept.
        keep(events, "${time()} SIM ${slot + 1} $event: " + if (event == SIP) "$report" else describeValue(value, 600))
        when (report) {
            null -> Unit
            is MotoReport.NrPower -> note(slot) { it.with(power = report.dbm to now) }
            is MotoReport.NrState -> note(slot) { it.with(state = report) }
            is MotoReport.NrBeam -> note(slot) { it.with(beam = report.index to nrPci[slot]) }
            is MotoReport.Rtcp -> note(slot) { it.with(rtcp = report to now) }
            is MotoReport.Event -> onEvent(slot, MotoReport.at(value)?.takeIf { it in now - LATE_MS..now } ?: now, report.title, report.detail)
        }
    }

    private fun note(slot: Int, change: (Nr) -> Nr) {
        nr.compute(slot) { _, before -> change(before ?: Nr()) }
    }

    /** The index of the SIM's serving NR cell: the only one, or the first listed. */
    private fun nrCell(sim: SimRadio): Int? = sim.cells.indexOfFirst { it.rat == Rat.NR && it.role != CellRole.NEIGHBOUR }.takeIf { it >= 0 }

    /** Asks once for each SIM served on LTE; false once the service has given nothing [GIVE_UP] times in a row. */
    internal fun round(): Boolean {
        val talking = calling()
        for (slot in talking) subscriptions[slot]?.let { subId -> service.speechCodec(subId)?.let { spoken[slot] = it to clock() } }
        for ((slot, now) in served) {
            val (lte, why) = service.lteData(now.subId)
            val rrc = service.lteRrcState(now.subId)
            if (lte == null && rrc != null) {
                refused = 0
                keep(asked, "${time()} SIM ${slot + 1} EARFCN ${now.earfcn}, RSRP ${now.rsrp ?: "–"}: RRC $rrc, no LTE data, ${why ?: "nothing"}")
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
            keep(asked, "${time()} SIM ${slot + 1} EARFCN ${lte.dlChannel}, RSRP ${now.rsrp ?: "–"}: RRC ${rrc ?: "–"}, txPower ${lte.txPower ?: "–"}")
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
    fun hasFresh(now: Long = clock()): Boolean = nr.isNotEmpty() || taken.values.any { now - it.at <= FRESH_MS } || spoken.values.any { now - it.second <= FRESH_MS }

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
        val told = nr[sim.slot]
        // The modem names a leg before Android's mode turns NSA.
        val onNr = sim.primary?.rat == Rat.NR || sim.mode == NetworkMode.NR_NSA || sim.primary?.rat == Rat.LTE && told?.state?.let { !it.standalone && it.carriers.isNotEmpty() } == true
        val state = told?.state?.takeIf { onNr && it.standalone == (sim.primary?.rat == Rat.NR) }
        val nrPower = told?.power?.takeIf { onNr && state?.rrc != "IDLE" && now - it.second <= NR_FRESH_MS }?.first?.toDouble()
        val rtcp = told?.rtcp?.takeIf { sim.slot in calling() && now - it.second <= RTCP_FRESH_MS }?.first
        val codec = spoken[sim.slot]?.takeIf { now - it.second <= FRESH_MS }?.first ?: rtcp?.codec
        val power = figure?.power?.takeIf { tenths }?.let { it / 10.0 }?.takeIf { it in TX_DBM }
        val own = before ?: DiagStats(1_000L, emptyList(), ratesMeasured = false)
        val totals = own.totals ?: SourceTotals()
        val filled = own.copy(
            totals = totals.copy(lteTxPower = totals.lteTxPower ?: power, nrTxPower = totals.nrTxPower ?: nrPower).orNone(),
            lteRrcState = own.lteRrcState ?: figure?.rrc,
            nrRrcState = own.nrRrcState ?: state?.rrc?.takeIf { state.standalone },
            callLink = own.callLink ?: rtcp?.roundTripMs?.let { CallLink(it, null, null) },
            speech = own.speech ?: codec?.let { SpeechCodecs(it, it) },
        )
        val placed = if (onNr) withNr(sim, state, told?.beam) else sim
        return if (filled == own) placed else placed.copy(diag = filled)
    }

    /**
     * The SIM with the NR carriers the modem names, all of them, and the beam reported on its NR cell. In SA the list
     * must be of the serving cell. Cells Android lists take only what they lack; its cells without a PCI are matched by
     * channel and band first, so that none stands twice.
     */
    private fun withNr(sim: SimRadio, state: MotoReport.NrState?, beam: Pair<Int, Int?>?): SimRadio {
        val named = state?.carriers.orEmpty().filter { it.pci != null }
        val serving = sim.primary?.takeIf { it.rat == Rat.NR }
        val carriers = if (serving?.pci != null && named.firstOrNull()?.pci != serving.pci) emptyList() else named
        var full = sim
        if (carriers.isNotEmpty()) {
            val left = carriers.filter { carrier -> sim.cells.none { it.rat == Rat.NR && it.role != CellRole.NEIGHBOUR && it.pci == carrier.pci } }.toMutableList()
            val cells = sim.cells.map { cell ->
                if (cell.rat != Rat.NR || cell.role == CellRole.NEIGHBOUR || cell.pci != null) return@map cell
                val own = left.firstOrNull { (cell.arfcn == null || it.ssbArfcn == null || cell.arfcn == it.ssbArfcn) && (cell.band == null || it.band == null || cell.band == it.band) } ?: return@map cell
                left -= own
                cell.copy(pci = own.pci)
            }
            full = sim.copy(cells = cells).withCarriers(
                carriers.mapIndexed { index, it -> ShellCarrier(primary = index == 0 && serving != null, Rat.NR, it.pci, it.ssbArfcn, it.band, it.widthMhz?.let { mhz -> mhz * 1000 }) },
            )
            if (full == sim) full = sim
        }
        val at = beam?.let { nrCell(full) } ?: return full
        val cell = full.cells[at]
        if (cell.beam != null || beam.second != null && beam.second != cell.pci) return full
        return full.copy(cells = full.cells.toMutableList().also { it[at] = cell.copy(beam = beam.first) })
    }

    /** What was asked and heard lately, for the debug archive. */
    fun report(): String = buildString {
        appendLine("Power in tenths of dBm: ${if (tenths) "yes" else "not known"}")
        for ((name, lines) in listOf("Asked" to asked, "Reported" to events)) {
            appendLine("$name:")
            synchronized(lines) { lines.toList() }.forEach { appendLine("  $it") }
        }
    }

    fun stop() {
        synchronized(heard) {
            heard.values.forEach { (_, open) -> open?.close() }
            heard.clear()
        }
        served.clear()
        taken.clear()
        spoken.clear()
        nr.clear()
        service.close()
    }

    private fun keep(lines: ArrayDeque<String>, line: String) = synchronized(lines) {
        lines.addLast(line)
        while (lines.size > KEPT) lines.removeFirst()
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

        /** NR power comes with the uplink's own reports, RTCP every few seconds of a call. */
        private const val NR_FRESH_MS = 10_000L
        private const val RTCP_FRESH_MS = 15_000L

        /** How long after the modem a report may come. */
        private const val LATE_MS = 30_000L

        private const val SIP = "onImsSignalling"

        fun likely(): Boolean = Build.MANUFACTURER.equals("motorola", ignoreCase = true) || Build.BRAND.equals("motorola", ignoreCase = true)
    }
}
