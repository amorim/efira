package com.efira.app.modem.shizuku

import android.content.Context
import android.os.Build
import com.efira.app.BuildConfig
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SecondaryLevels
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.toJson
import kotlin.concurrent.thread
import kotlin.math.abs

/** What the service mode reader has now, for the background window's state. */
internal data class ServiceModeReading(
    /** A report from a complete screen within [ShellSamsung.FRESH_MS]. */
    val fresh: Boolean,
    /** 0-based SIM slot the report was merged into, else the one its screen names; null if neither. */
    val slot: Int?,
    /** Kind of the last complete screen; null before the first. */
    val kind: ServiceModeKind?,
    /** The fresh report reached a reading: one SIM's serving cell matched it. */
    val merged: Boolean = false,
    /** When the menu last logged a row, wall clock ms: it logs only while it is on a screen. 0: never. */
    val rowAt: Long = 0L,
) {
    companion object {
        val NONE = ServiceModeReading(fresh = false, slot = null, kind = null)
    }
}

/**
 * Samsung `*#0011#` reader without root: follows `logcat -b main -s ModemServiceMode:I` as the shell user (through
 * Shizuku) and merges the last complete screen into [Reading.Cells]. Works whenever the service mode activity is
 * resumed: on screen, in split screen or a pop-up window, or on the background window's virtual display.
 * [onLine] runs on the follower's thread, the rest on the reading thread: state changes are synchronized.
 */
internal class ShellSamsung(
    private val clock: () -> Long = System::currentTimeMillis,
    /** The SIM slot the background window opened the menu on; null without the window. */
    private val opened: () -> Int? = { null },
    /** Slots of the SIMs with a call; empty if the phone doesn't tell which. */
    private val calling: () -> Set<Int> = { emptySet() },
    /** A row was logged: [settle] is due once they stop. Called for each, on the follower's thread. */
    private val onRow: () -> Unit = {},
    /** A complete screen gave a report. */
    private val onScreen: () -> Unit = {},
    model: String = Build.MODEL.orEmpty(),
) {
    private val knownUnits = ServiceModeParser.printsKnownUnits(model)

    private val log = ServiceModeLog()

    @Volatile
    private var latest: ServiceModeReport? = null

    @Volatile
    private var heardAt = 0L

    @Volatile
    private var lastKind: ServiceModeKind? = null

    @Volatile
    private var mergedSlot: Int? = null

    /** Slots of the SIMs in the call the menu shows; empty while it shows none, or where the phone doesn't tell the SIM. */
    @Volatile
    private var callers: Set<Int> = emptySet()

    private val levels = SecondaryLevels()

    /** The NR neighbours of the last page with any, whether an NR cell was in use on it, and when they last moved between two pages of LTE alone. */
    private var near: List<ServiceModeNrNeighbour> = emptyList()
    private var nearOnNr = false
    private var nearMovedAt = 0L

    /** Technology of the page last journaled; null while the menu gives none. */
    private var journaled: String? = null

    /** When the menu was closed after [journaled]; 0 while it is open, or once that is said. */
    private var closedAt = 0L

    @Volatile
    private var tail: Running? = null

    /** Latest report if fresh at [now]; null when the menu is closed, shows no readable page, or is silent. */
    fun fresh(now: Long = clock()): ServiceModeReport? {
        // The screen's completion goes by the wall clock: a reading may be taken before its last row.
        settle(clock())
        val report = latest ?: return null
        if (now - heardAt >= FRESH_MS) return null
        if (now - report.atMs !in -CLOCK_SKEW_MS..FRESH_MS) return null
        return report
    }

    /** True while fresh service mode readings are arriving. */
    val active: Boolean get() = fresh() != null

    /** One-line summary while active, for checks and the debug archive; null when idle. */
    val status: String?
        get() = fresh()?.let(::describe)

    fun reading(now: Long = clock()): ServiceModeReading {
        val report = fresh(now)
        return ServiceModeReading(report != null, report?.let { mergedSlot ?: it.simSlot }, lastKind, merged = report != null && mergedSlot != null, rowAt = log.rowAtMs)
    }

    /** Starts following `ModemServiceMode:I` if not already running. */
    fun ensure(runner: ShellRunner) {
        if (tail?.alive == true) return
        tail?.stop()
        val process = runCatching { runner.start(COMMAND) }.getOrNull() ?: return
        tail = process
        ServiceModeTrace.readerStarted(clock())
        thread(name = "efira-shell-sec-mode", isDaemon = true) {
            runCatching {
                process.output.bufferedReader().forEachLine(::onLine)
            }
        }
    }

    /** Feeds one raw `logcat -b main -v epoch -s ModemServiceMode:I` line. */
    @Synchronized
    internal fun onLine(raw: String) {
        val done = log.onLine(raw, clock())
        if (log.destroyedNow) {
            ServiceModeTrace.destroyed(clock())
            drop()
            // The closed screen's kind no longer describes what is on screen.
            lastKind = null
            if (journaled != null && closedAt == 0L) closedAt = clock()
            return
        }
        if (!log.rowNow) return
        ServiceModeTrace.rowHeard(clock())
        done?.let(::consume)
        onRow()
    }

    /** Enriches [reading] with the freshest service mode report when exactly one SIM's serving cell matches it. */
    fun apply(reading: Reading.Cells): Reading.Cells {
        val report = fresh(reading.snapshot.takenAt) ?: return reading
        val merge = report.mergeInto(reading, opened(), callersOf(report), levels)
        mergedSlot = merge.slot
        ServiceModeTrace.merged(merge.slot, merge.reason)
        return merge.reading
    }

    /** [reading] with the serving NR cell's own channel, which only the radio's [carriers] (by slot) name: seen on an Exynos. */
    fun withChannels(reading: Reading.Cells, carriers: Map<Int, List<ShellCarrier>>): Reading.Cells =
        if (lastKind == ServiceModeKind.EXYNOS_NR || lastKind == ServiceModeKind.EXYNOS_LTE) reading.withNrChannels(carriers) else reading

    /**
     * The SIMs whose call [report] shows. Its rows outlive the call's own state by a screen or two: until a screen comes
     * without them, they stay the last caller's.
     */
    private fun callersOf(report: ServiceModeReport): Set<Int> {
        callers = if (report.call == null) emptySet() else calling().ifEmpty { callers }
        return callers
    }

    fun stop() {
        tail?.stop()
        tail = null
        callers = emptySet()
        synchronized(this) {
            log.reset()
            latest = null
            heardAt = 0L
            lastKind = null
            mergedSlot = null
            journaled = null
            closedAt = 0L
        }
    }

    /** Takes the screen whose rows have stopped coming, rather than waiting for the next one's. */
    @Synchronized
    fun settle(now: Long = clock()) {
        log.settle(now)?.let(::consume)
        // Opened for the other SIM, the menu closes and is back within a second or two: no news.
        if (closedAt != 0L && now - closedAt >= CLOSED_MS) {
            closedAt = 0L
            journaled = null
            ModemJournal.add("Samsung ServiceMode closed")
        }
    }

    /** One complete screen: the report it gives replaces the last; a screen without one ends the last. */
    private fun consume(screen: ServiceModeScreen) {
        val read = ServiceModeParser.read(screen, knownUnits)
        lastKind = read.kind
        val now = clock()
        val reason = when {
            read.kind == ServiceModeKind.MENU -> "menu"
            read.report == null && (read.kind == ServiceModeKind.UNKNOWN || read.kind.name.endsWith("OTHER")) -> "kind not read"
            read.report == null -> "no serving-cell fields"
            now - read.report.atMs !in -CLOCK_SKEW_MS..FRESH_MS -> "stale"
            else -> null
        }
        ServiceModeTrace.frame(screen, read, reason)
        val report = read.report
        if (reason != null || report == null) {
            // Lines replayed from the log buffer on start are old: they neither set nor end a report.
            if (reason != "stale") drop()
            return
        }
        latest = report.withLiveNeighbours(now)
        heardAt = now
        closedAt = 0L
        // One line per technology; the figures of the last screen are in [ServiceModeTrace].
        val technology = when {
            report.gsm != null -> "GSM"
            report.primary == null -> "NR SA"
            report.nr != null -> "LTE + NR"
            else -> "LTE"
        }
        if (technology != journaled) {
            journaled = technology
            ModemJournal.add("Samsung ServiceMode: $technology")
        }
        onScreen()
    }

    /**
     * On LTE alone an Exynos keeps the rows of the last NR cell's neighbours for as long as it measures none: they count only
     * once their figures have moved there, and [NEAR_MS] on.
     */
    private fun ServiceModeReport.withLiveNeighbours(now: Long): ServiceModeReport {
        if (nrNeighbours.isEmpty()) return this
        val onNr = nr != null
        if (onNr || nearOnNr || near.isEmpty()) nearMovedAt = 0L else if (nrNeighbours != near) nearMovedAt = now
        near = nrNeighbours
        nearOnNr = onNr
        return if (onNr || nearMovedAt != 0L && now - nearMovedAt < NEAR_MS) this else copy(nrNeighbours = emptyList())
    }

    private fun drop() {
        near = emptyList()
        nearMovedAt = 0L
        latest = null
        heardAt = 0L
        mergedSlot = null
    }

    /** "Samsung ServiceMode: n3 · RSRP RSRQ SINR width SCS": bands and the kinds of figure read. */
    private fun describe(report: ServiceModeReport): String {
        val bands = ArrayList<String>()
        report.gsm?.let { g -> g.bandMhz?.let { bands += "GSM $it" } ?: run { bands += "GSM" } }
        report.primary?.band?.let { bands += "B$it" }
        for ((_, sc) in report.secondaries.toSortedMap()) sc.band?.let { bands += "B$it" }
        report.nr?.let { nr -> bands += nr.band?.let { "n$it" } ?: "NR" }
        for (sc in report.nrSecondaries) sc.band?.let { bands += "n$it" }
        val what = LinkedHashSet<String>()
        listOfNotNull(report.primary, report.secondaries.values.firstOrNull()).forEach { c ->
            if (c.rsrp != null) what += "RSRP"
            if (c.rsrq != null) what += "RSRQ"
            if (c.sinr != null) what += "SINR"
            if (c.bandwidthKhz != null) what += "width"
        }
        report.nr?.let { nr ->
            if (nr.rsrp != null) what += "RSRP"
            if (nr.rsrq != null) what += "RSRQ"
            if (nr.sinr != null) what += "SINR"
            if (nr.bandwidthKhz != null) what += "width"
            if (nr.scsKhz != null) what += "SCS"
            if (nr.puschDbm != null || nr.pucchDbm != null) what += "Tx"
        }
        report.nr?.let { nr ->
            if (nr.cqi != null) what += "CQI"
            if (nr.ri != null) what += "rank"
            if (nr.mcs != null || nr.ulMcs != null) what += "MCS"
            if (nr.layers != null || nr.ulLayers != null) what += "layers"
            if (nr.bler != null) what += "BLER"
        }
        if (report.rank != null) what += "rank"
        if (report.cqi != null) what += "CQI"
        if (report.dlModulation != null || report.ulModulation != null) what += "modulation"
        if (report.rbDl != null || report.rbUl != null) what += "RB"
        report.totals?.let { t ->
            if (listOf(t.lteDown, t.lteUp, t.nrDown, t.nrUp).any { it != null }) what += "Thput"
            if (t.lteTxPower != null || t.nrTxPower != null) what += "Tx"
        }
        if (report.primary?.puschDbm != null) what += "Tx"
        report.gsm?.let { g -> if (g.rssiDbm != null) what += "RSSI" }
        when {
            report.secondaries.values.any { it.active } || report.nrSecondaries.any { it.active == true } -> what += "CA"
            report.secondaries.isNotEmpty() || report.nrSecondaries.isNotEmpty() -> what += "CA configured"
        }
        val head = if (bands.isEmpty()) "Samsung ServiceMode" else "Samsung ServiceMode: ${bands.joinToString("+")}"
        return if (what.isEmpty()) head else "$head · ${what.joinToString(" ")}"
    }

    companion object {
        const val SERVICE_MODE_PACKAGE = "com.sec.android.RilServiceModeApp"

        /** Recent buffer lines kept on attach so an already-open screen is parsed immediately. */
        val COMMAND = arrayOf("logcat", "-b", "main", "-v", "epoch", "-T", "60", "-s", "ModemServiceMode:I")

        /** Reports older than this are dropped (the menu refreshes about every second while resumed). */
        const val FRESH_MS = 10_000L

        /** A measured neighbour's figures move within this: at rest the pauses reach 40 s. */
        const val NEAR_MS = 60_000L

        /** Closed for this long, the menu is said to be closed. */
        const val CLOSED_MS = 10_000L

        /** Tolerance for minor wall-clock differences between logcat epoch and System.currentTimeMillis(). */
        private const val CLOCK_SKEW_MS = 5_000L

        /** True on Samsung phones (or in debug builds with `debug.efira.samsung=1`). */
        fun likely(): Boolean =
            Build.MANUFACTURER.equals("samsung", ignoreCase = true) ||
                Build.BRAND.equals("samsung", ignoreCase = true) ||
                debugForced()

        /** True on Android 10+ Samsung phones where Samsung's service mode package is installed. */
        fun windowSupported(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
            if (debugForced()) return true
            if (!likely()) return false
            return runCatching { context.packageManager.getPackageInfo(SERVICE_MODE_PACKAGE, 0) }.isSuccess
        }

        internal fun debugForced(): Boolean = BuildConfig.DEBUG && runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "debug.efira.samsung") == "1"
        }.getOrDefault(false)
    }
}

/**
 * The reading with the NR PCell's or PSCell's own channel from the radio's [carriers] (by slot): on an Exynos they name the carrier's
 * middle (373020 on a 20 MHz n3 carrier whose uplink its service mode puts on 354020), the cells the SSB.
 */
internal fun Reading.Cells.withNrChannels(carriers: Map<Int, List<ShellCarrier>>): Reading.Cells {
    val told = HashMap<Int, String>()
    val sims = snapshot.sims.map { sim ->
        val diag = sim.diag?.takeIf { !it.ratesMeasured } ?: return@map sim
        val pcell = diag.nr.firstOrNull { it.pcell == true && it.dlArfcn == null } ?: return@map sim
        val own = carriers[sim.slot]?.firstOrNull { it.rat == Rat.NR && it.pci == pcell.pci && (it.primary || sim.primary?.rat == Rat.LTE) }?.arfcn ?: return@map sim
        val halfMhz = (pcell.bandwidthMhz ?: return@map sim) / 2.0
        // The same number: the SSB's again, not the carrier's.
        if (own.toLong() == pcell.arfcn || abs(nrArfcnMhz(own) - nrArfcnMhz(pcell.arfcn.toInt())) >= halfMhz) return@map sim
        val filled = diag.copy(nr = diag.nr.map { if (it === pcell) it.copy(dlArfcn = own.toLong()) else it })
        told[sim.slot] = filled.toJson().toString()
        sim.copy(diag = filled)
    }
    return if (told.isEmpty()) this else copy(snapshot = snapshot.copy(sims = sims), stats = stats + told)
}
