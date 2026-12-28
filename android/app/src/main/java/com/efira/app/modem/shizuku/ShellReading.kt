package com.efira.app.modem.shizuku

import android.content.Context
import com.efira.app.BuildConfig
import com.efira.app.modem.DataLink
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Reading
import com.efira.app.modem.ShellStats
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.ShellLogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Runs commands as the shell user, through Shizuku or through `su` on a rooted test phone (debug builds). */
internal interface ShellRunner {
    /** True when commands can run now without a permission prompt. */
    val available: Boolean

    /** Runs one command and returns its output. */
    suspend fun run(command: String): String

    /** Starts a long-running command whose output is read as it arrives; [Running.stop] ends it. */
    fun start(command: Array<String>): Running

    /** The output of a command that may take longer than [run] waits: read to its end, ended when cancelled. */
    suspend fun whole(command: String): String {
        val process = runInterruptible(Dispatchers.IO) { start(arrayOf("/system/bin/sh", "-c", command)) }
        return suspendCancellableCoroutine { waiting ->
            waiting.invokeOnCancellation { process.stop() }
            // Reading can't be interrupted, so it has a thread of its own; the end of the command releases it.
            thread(name = "efira-shell-whole", isDaemon = true) {
                val said = runCatching { process.output.bufferedReader().readText() }
                process.stop()
                waiting.resumeWith(said)
            }
        }
    }
}

private object ShizukuRunner : ShellRunner {
    override val available: Boolean get() = ShizukuAccess.allowed()

    override suspend fun run(command: String): String = ShizukuShell.run(command)

    override fun start(command: Array<String>): Running = ShizukuShell.start(command)
}

/**
 * Runs the same commands as the shell user through su, to test without Shizuku on a rooted phone. Debug builds only:
 * `adb shell setprop debug.efira.shellsu 1` together with debug.efira.noroot.
 */
private object SuShellRunner : ShellRunner {
    override val available: Boolean get() = true

    override suspend fun run(command: String): String = runInterruptible(Dispatchers.IO) {
        val process = ProcessBuilder("su", "2000", "-c", command).redirectErrorStream(true).start()
        try {
            process.inputStream.bufferedReader().readText().trim()
        } finally {
            process.destroy()
        }
    }

    override fun start(command: Array<String>): Running {
        val process = ProcessBuilder("su", "2000", "-c", command.joinToString(" ") { it.asShellWord() }).start()
        return Running(process.inputStream, process::isAlive, process::destroy)
    }
}

/**
 * What telephony tells the shell user beyond the cells any app gets (no root; commands run through Shizuku): CA
 * carriers and data connections from telephony's registry, and events from the radio log, followed live. The log
 * announces carrier and connection changes, so the registry is polled on those and otherwise rarely; where the log is
 * silent it is polled as often as the cells. Never prompts: reads only while Shizuku runs and has granted access.
 *
 * With [byRoot] the same commands go through root's shell, for a rooted UNISOC phone; what needs a call of Shizuku's own is left out.
 */
class ShellReading(
    private val context: Context,
    /** The raw stream's level where the modem's log is read here (UNISOC): 0 off, 1 standard, 2 everything. */
    private val rawDiag: () -> Int = { 0 },
    /** How often readings are wanted, ms, where the modem's log is read here (UNISOC). */
    private val rateMs: () -> Long = { 1_000 },
    private val byRoot: Boolean = false,
    /** Merges MediaTek engineering messages into Android's cells (MediatekSource.withEm); null skips them. */
    private val withEm: ((Reading.Cells, com.efira.app.modem.mtk.MtkLayout, Map<Int, Map<String, ByteArray>>) -> Reading.Cells)? = null,
) {
    /** Receives events and data connections as raw logs under ShellLogs' codes, for the session log. */
    var onLogs: (List<QcLogRaw>) -> Unit = {}

    /** Receives that log's raw stream. */
    var onDiag: ((com.efira.app.modem.log.DiagRecord) -> Unit)? = null

    /** On a Samsung: told true at each round while the service mode's log is followed, false once it no longer is. */
    var onSamsung: (Boolean) -> Unit = {}

    /** On a Samsung: the service mode has a new screen. */
    var onSamsungScreen: () -> Unit = {}

    /** The SIM slot the background window has the service mode open on; null when it has it on none. */
    var samsungSlot: () -> Int? = { null }

    /** Slots of the SIMs with a call, for a maker's figures that name no SIM. */
    var calling: () -> Set<Int> = { emptySet() }

    /** The modem's own log node, for a UNISOC modem read by root. */
    internal var node: UnisocNode? = null

    /** [readings] is being collected. */
    @Volatile
    var running = false
        private set

    /** True while the registry answers, so readings carry the shell-user data. */
    val active: Boolean get() = answeredAt != 0L && System.currentTimeMillis() - answeredAt < FRESH_MS

    /** One-line status for the checks and the debug archive; null before the first try. */
    @Volatile
    var status: String? = null
        private set

    /** Latest carriers per phone, from the registry or the log. */
    private val carriers = ConcurrentHashMap<Int, List<ShellCarrier>>()

    /** When the registry last answered; 0 until it does. */
    @Volatile
    private var answeredAt = 0L

    /** Change lines (carriers, data calls) the log follower has read since it started. */
    @Volatile
    private var heard = 0L

    /** MediaTek L1 reader through the RIL, while running. */
    @Volatile
    private var mtk: ShellMtk? = null

    /** One-line status of the rootless MediaTek L1 read; null when not tried. */
    val mtkStatus: String? get() = mtk?.status

    /** True while MediaTek L1 data is being read. */
    val mtkOn: Boolean get() = mtk?.layout != null

    /** Passive Samsung `*#0011#` reader via `ModemServiceMode:I`, while running. */
    @Volatile
    private var samsung: ShellSamsung? = null

    /** One-line summary while Samsung service mode reports fresh data; null when idle. */
    val samsungStatus: String? get() = samsung?.status

    /** What the Samsung service mode reader has now, for the background window. */
    internal fun samsungReading(): ServiceModeReading = samsung?.reading() ?: ServiceModeReading.NONE

    private val samsungRrc = SamsungRrcLog()
    private val samsungCalls = SamsungCallLog()

    /** Passive OPPO / OnePlus / Realme telemetry follower (`RadioAtomTracker`, `OplusSignalSmooth`), while running. */
    @Volatile
    private var oplus: ShellOplus? = null

    /** One-line summary while OPlus telemetry reports fresh data; null when idle. */
    val oplusStatus: String? get() = oplus?.status

    /** UNISOC log reader through the phone's logger (`cplogctl`, rootless), while running. */
    @Volatile
    private var unisocLog: ShellUnisocLog? = null

    /** One-line state of the UNISOC modem-log read; null before it starts. */
    val unisocLogStatus: String? get() = unisocLog?.status

    /** UNISOC AT reader through vendor radio tools (`OemAt`), while running. */
    @Volatile
    private var unisoc: ShellUnisoc? = null

    /** One-line status of the rootless UNISOC AT read; null when not tried. */
    val unisocStatus: String? get() = unisoc?.status

    /** True while UNISOC reports fresh L1 carrier data, through AT or its modem log. */
    val unisocOn: Boolean get() = unisoc?.active == true || unisocLog?.hasFresh() == true

    /** True while the UNISOC modem log gives fresh cells. */
    val unisocLogOn: Boolean get() = unisocLog?.hasFresh() == true

    /** True while the UNISOC modem log is followed, so its signalling shows even without a serving cell. */
    val unisocLogLive: Boolean get() = unisocLog?.live == true

    /** UNISOC modem identity and log progress, from the followed log; null before it is read. */
    /** The modem's log has the cells of all SIMs. */
    val unisocLogSays: Boolean get() = unisocLog?.says() == true
    val unisocLogChip: String? get() = unisocLog?.chip
    val unisocLogFirmware: String? get() = unisocLog?.firmware
    val unisocLogBlocks: Long get() = unisocLog?.blocks ?: 0
    val unisocLogRecords: Long get() = unisocLog?.records ?: 0
    val unisocLogFile: String? get() = unisocLog?.logFile

    /** Latest cellular data connections by slot, from telephony's registry (with their APNs). */
    @Volatile
    private var linksBySlot: Map<Int, List<DataLink>> = emptyMap()

    fun linksOf(slot: Int): List<DataLink> = linksBySlot[slot].orEmpty()

    /** Motorola's telephony service reader (LTE transmit power), while running. */
    @Volatile
    private var moto: ShellMoto? = null

    /** One-line status of the Motorola telephony service read; null when not tried. */
    val motoStatus: String? get() = moto?.status

    /** What Motorola's service said lately, for the debug archive; null while it is not read. */
    fun motoReport(): String? = moto?.report()

    /** Latest Qualcomm RIL 5G properties (`ril.5ginfo_<slot>.*`) per SIM slot. */
    @Volatile
    private var rilNr: Map<Int, RilNrInfo> = emptyMap()

    /** One-line summary while Qualcomm RIL 5G properties report NR cell parameters; null otherwise. */
    val rilNrStatus: String? get() = if (active) ShellRilNr.describe(rilNr) else null

    /** Signalled when the log reports a change, so the registry is polled at once. */
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private val numbers = AtomicLong()

    private val qos = CallQos()

    /** Per-phone link estimates and the modem's latest activity counters. */
    private val capacities = LinkEstimates()

    /** Kept across watches: a channel's width does not depend on them. */
    private val lteWidths = LteWidths()

    @Volatile
    private var span: ModemActivity.Counters? = null

    /** Wall-clock time of [span], ms. */
    @Volatile
    private var spanWallMs: Long? = null

    /** Lock and per-phone state last logged, so only changes are logged again. */
    private val published = Any()
    private val linksShown = HashMap<Int, List<DataLink>>()
    private val statsShown = HashMap<Int, ShellStats>()

    /** A new log began: the state is logged again with the next answer, changed or not. */
    fun logBegan() = synchronized(published) {
        linksShown.clear()
        statsShown.clear()
    }

    /** Logs the phones' data connections, each with its QoS from the radio log. */
    private fun publishLinks(phones: Map<Int, ShellPhone>, at: Long) {
        val changed = synchronized(published) {
            phones.mapNotNull { (phone, state) ->
                val links = (state.links ?: return@mapNotNull null).map { qos.named(phone, it) }
                if (linksShown.put(phone, links) == links) null else ShellLogs.links(numbers.incrementAndGet(), at, phone + 1, links)
            }
        }
        if (changed.isNotEmpty()) onLogs(changed)
    }

    /** Logs each phone's link estimate (per SIM) and the modem activity counters (modem-wide). */
    private fun publishStats(phones: Set<Int>, at: Long) {
        val time = span
        val changed = synchronized(published) {
            phones.mapNotNull { phone ->
                val capacity = capacities[phone]
                // Nothing new, and nothing previously logged has gone.
                if (capacity == null && time == null && phone !in statsShown) return@mapNotNull null
                val stats = ShellStats(capacity?.first, capacity?.second, time?.txMs.orEmpty(), time?.rxMs, time?.idleMs, time?.sleepMs, spanWallMs.takeIf { time != null })
                if (statsShown.put(phone, stats) == stats) null else ShellLogs.stats(numbers.incrementAndGet(), at, phone + 1, stats)
            }
        }
        if (changed.isNotEmpty()) onLogs(changed)
    }

    /** The modem's log brought new cells. */
    private val logNews = Channel<Unit>(Channel.CONFLATED)

    /** [base] (Android's readings) enriched with the shell-user data while collected. */
    fun readings(base: Flow<Reading>): Flow<Reading> = flow {
        coroutineScope {
            val watcher = launch(Dispatchers.IO) { watch() }
            running = true
            try {
                var first = true
                val shown = base.pacedByLog(logNews, rateMs, live = { unisocLog?.hasFresh() == true }) { reading ->
                    // The first reading waits briefly for the registry, so a fuller one doesn't follow a second later.
                    if (first && runner().available) withTimeoutOrNull(FIRST_WAIT_MS) { while (answeredAt == 0L) delay(50) }
                    first = false
                    enriched(reading)
                }
                shown.collect { emit(it) }
            } finally {
                running = false
                watcher.cancel()
            }
        }
    }

    private fun runner(): ShellRunner = if (byRoot) RootRunner else if (BuildConfig.DEBUG && property("debug.efira.shellsu") == "1") SuShellRunner else ShizukuRunner

    private fun property(name: String): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as? String
    }.getOrNull()

    private fun enriched(reading: Reading): Reading {
        // The modem's own log is read (MediatekSource.overShell): it says all of this itself.
        if (reading !is Reading.Cells || reading.snapshot.source == SourceKind.MEDIATEK) return reading
        val now = reading.snapshot.takenAt
        for (sim in reading.snapshot.sims) lteWidths.note(sim, now)
        val freshRegistry = now - answeredAt < FRESH_MS
        val sec = samsung
        val freshSamsung = sec?.fresh(now) != null
        val op = oplus
        val freshOplus = op?.hasFresh(now) == true
        val uni = unisoc
        uni?.observe(reading)
        val freshUnisoc = uni?.hasFresh(now) == true
        val ulog = unisocLog
        val freshUnisocLog = ulog?.hasFresh(now) == true
        val mo = moto
        mo?.observe(reading)
        val freshMoto = mo?.hasFresh(now) == true
        if (!freshRegistry && !freshSamsung && !freshOplus && !freshUnisoc && !freshUnisocLog && !freshMoto && !samsungRrc.known && !samsungCalls.known) return reading
        val sims = if (freshRegistry) reading.snapshot.sims.map { sim -> sim.withCarriers(carriers[sim.slot]) { lteWidths.of(sim, it) } } else reading.snapshot.sims
        var shown = reading.copy(snapshot = reading.snapshot.copy(source = SourceKind.SHIZUKU, sims = sims))
        // MediaTek figures, when its L1 is read through the RIL.
        val reader = mtk
        val layout = reader?.layout
        val apply = withEm
        if (reader != null && layout != null && apply != null) {
            val fresh = reader.fresh().takeIf { it.isNotEmpty() }
            if (fresh != null) shown = runCatching { apply(shown, layout, fresh) }.getOrDefault(shown)
        }
        // Samsung service mode figures, when `*#0011#` is open and logging.
        if (sec != null && freshSamsung) {
            shown = runCatching { sec.apply(shown) }.getOrDefault(shown)
            if (freshRegistry) shown = runCatching { sec.withChannels(shown, carriers) }.getOrDefault(shown)
        }
        // After it: the log has a change at once, the menu's next page up to 1.5 s later.
        if (samsungRrc.known) shown = runCatching { samsungRrc.apply(shown) }.getOrDefault(shown)
        if (samsungCalls.known) shown = runCatching { samsungCalls.apply(shown, calling()) }.getOrDefault(shown)
        // OPPO / OnePlus / Realme telemetry (BLER, Tx power, raw SINR) from logcat.
        if (op != null && freshOplus) {
            shown = runCatching { op.apply(shown) }.getOrDefault(shown)
        }
        // UNISOC engineering AT figures, when queried through its radio tools.
        if (uni != null && freshUnisoc) {
            shown = runCatching { uni.apply(shown) }.getOrDefault(shown)
        }
        // UNISOC modem log figures and cells, read live through the phone's logger.
        if (ulog != null && freshUnisocLog) {
            shown = runCatching { ulog.apply(shown) }.getOrDefault(shown)
        }
        // Motorola's telephony service: the RRC state, the LTE transmit power, a call's codec.
        if (mo != null && freshMoto) {
            shown = runCatching { mo.apply(shown) }.getOrDefault(shown)
        }
        // Qualcomm RIL 5G properties (NR-ARFCN, PCI, band, width, SCS) on active NR legs.
        val nrProps = if (freshRegistry) rilNr else emptyMap()
        if (nrProps.isNotEmpty()) {
            shown = runCatching { ShellRilNr.mergeInto(shown, nrProps) }.getOrDefault(shown)
        }
        return shown
    }

    /** Keeps the log follower alive and polls the registry until cancelled. */
    private suspend fun watch() = coroutineScope {
        var tail: Running? = null
        var followedAt = 0L
        var said: String? = null
        fun say(line: String) {
            status = line
            if (line != said) ModemJournal.add(line)
            said = line
        }
        fun forget() {
            answeredAt = 0
            carriers.clear()
            linksBySlot = emptyMap()
            capacities.clear()
            rilNr = emptyMap()
        }
        // A new watch may write to a new log, so everything is logged again.
        logBegan()
        span = null
        spanWallMs = null
        var phonesKnown = emptySet<Int>()
        var registryHadCarriers = false
        var pastJob: kotlinx.coroutines.Job? = null
        var pastAt = 0L
        var mtkJob: kotlinx.coroutines.Job? = null
        var unisocJob: kotlinx.coroutines.Job? = null
        var unisocLogJob: kotlinx.coroutines.Job? = null
        var motoJob: kotlinx.coroutines.Job? = null
        fun motoOff() {
            motoJob?.cancel()
            motoJob = null
            moto?.stop()
            moto = null
        }
        // A service mode screen is taken as soon as its rows stop, not when the next one starts a second later.
        val rows = Channel<Unit>(Channel.CONFLATED)
        launch {
            for (row in rows) {
                while (withTimeoutOrNull(ServiceModeLog.QUIET_MS) { rows.receive() } != null) Unit
                samsung?.settle()
            }
        }
        // Modem activity comes from a telephony call, not a shell command, so only through Shizuku.
        launch {
            var before: ModemActivity.Counters? = null
            var beforeAt = 0L
            while (isActive) {
                delay(ACTIVITY_MS)
                if (runner() !== ShizukuRunner || !ShellCalls.available) continue
                val now = runCatching { ShellCalls.activity()?.let(ModemActivity::parse) }.getOrNull() ?: continue
                val at = android.os.SystemClock.elapsedRealtime()
                ModemActivity.between(before, now)?.let {
                    span = it
                    spanWallMs = (at - beforeAt).takeIf { beforeAt > 0 }
                    publishStats(phonesKnown, System.currentTimeMillis())
                }
                before = now
                beforeAt = at
            }
        }
        try {
            while (isActive) {
                val started = System.currentTimeMillis()
                val runner = runner()
                if (!runner.available) {
                    if (answeredAt != 0L || tail != null) say(if (byRoot) "Root's shell reading off: root access was taken back" else "Shizuku reading off: Shizuku is not running or has not allowed the app")
                    forget()
                    tail?.stop()
                    tail = null
                    if (samsung != null) onSamsung(false)
                    samsung?.stop()
                    samsung = null
                    oplus?.stop()
                    oplus = null
                    unisocJob?.cancel()
                    unisocJob = null
                    unisoc?.stop()
                    unisoc = null
                    unisocLogJob?.cancel()
                    unisocLogJob = null
                    unisocLog?.stop()
                    unisocLog = null
                    motoOff()
                    samsungRrc.clear()
                    followIms(runner, null)
                    pace.leave(onLogs)
                    samsungCalls.clear()
                    registryHadCarriers = false
                    delay(IDLE_MS)
                    continue
                }
                if (tail?.alive != true) {
                    heard = 0
                    followedAt = started
                    // A follower that keeps breaking off does not have the past read each time.
                    val past = started - pastAt > PAST_AGAIN_MS
                    if (past) qos.anew()
                    tail = runCatching { follow(runner) }.getOrNull()
                    if (past && tail != null) {
                        pastAt = started
                        pastJob?.cancel()
                        pastJob = launch { readPast(runner) }
                    }
                }
                if (ShellSamsung.likely()) {
                    (samsung ?: ShellSamsung(opened = { samsungSlot() }, calling = { this@ShellReading.calling() }, onRow = { rows.trySend(Unit) }, onScreen = { onSamsungScreen() }).also { samsung = it }).ensure(runner)
                    onSamsung(true)
                }
                if (ShellOplus.likely()) {
                    (oplus ?: ShellOplus().also { oplus = it }).ensure(runner)
                }
                try {
                    // grep exits 1 when nothing matches: an empty answer, not a failure.
                    val combined = withTimeoutOrNull(POLL_TIMEOUT_MS) {
                        val service = if (ShellSamsung.likely()) "echo $IMS_MARK; pidof ${SamsungCallLog.IMS_SERVICE}; " else ""
                        runner.run("${RegistryDump.COMMAND}; echo $RIL_NR_MARK; ${ShellRilNr.COMMAND}; ${service}true")
                    } ?: throw IOException("telephony's registry did not answer")
                    val text = combined.substringBefore(RIL_NR_MARK)
                    val rilText = combined.substringAfter(RIL_NR_MARK, "").substringBefore(IMS_MARK)
                    followIms(runner, combined.substringAfter(IMS_MARK, "").trim().substringBefore(' ').toIntOrNull())
                    val phones = RegistryDump.parse(text)
                    if (phones.isEmpty()) throw IOException("telephony's registry is not in the dump: ${text.take(120)}")
                    val now = System.currentTimeMillis()
                    if (phones.values.any { !it.carriers.isNullOrEmpty() }) registryHadCarriers = true
                    // Android 11 and some OEM builds omit carriers from telephony.registry; fall back to dumpsys phone.
                    val needPhoneFallback = phones.values.any { it.carriers == null } ||
                        (!registryHadCarriers && phones.values.all { it.carriers.isNullOrEmpty() })
                    val fallbackCarriers = if (needPhoneFallback) {
                        runCatching {
                            withTimeoutOrNull(POLL_TIMEOUT_MS) { runner.run("${PhoneDump.COMMAND}; true") }
                                ?.let(PhoneDump::parseCarriers)
                        }.getOrNull().orEmpty()
                    } else {
                        emptyMap()
                    }
                    for ((phone, state) in phones) {
                        val list = state.carriers?.takeIf { it.isNotEmpty() } ?: fallbackCarriers[phone] ?: state.carriers
                        list?.let { carriers[phone] = it }
                        capacities.registry(phone, state)
                    }
                    rilNr = ShellRilNr.parse(rilText)
                    linksBySlot = phones.mapValues { (_, state) -> state.links.orEmpty() }
                    answeredAt = now
                    phonesKnown = phones.keys
                    say(
                        when (runner) {
                            SuShellRunner -> "Shell-user reading on (su, for testing): $WHAT"
                            RootRunner -> "Root's shell reading on: $WHAT"
                            else -> "Shizuku reading on: $WHAT"
                        },
                    )
                    publishLinks(phones, now)
                    publishStats(phones.keys, now)
                    // MediaTek: start the L1 read once per watch (an OEM request through telephony: Shizuku only).
                    if (mtkJob == null && runner === ShizukuRunner && com.efira.app.modem.mtk.MediatekSource.likely() && ShellCalls.mtkAtAvailable) {
                        val reader = ShellMtk(runner).also { mtk = it }
                        mtkJob = launch { reader.run(phones.keys.sorted()) }
                    }
                    // UNISOC: start the AT reader once per watch (vendor Binder radio tools: Shizuku only).
                    if (unisocJob == null && runner === ShizukuRunner && com.efira.app.modem.unisoc.UnisocSource.likely()) {
                        val reader = ShellUnisoc(transport = { ShellUnisoc.oemTransport(context) }).also { unisoc = it }
                        unisocJob = launch { reader.run(phones.keys.sorted()) }
                    }
                    if (unisocLogJob == null && (runner === ShizukuRunner || runner === RootRunner) && com.efira.app.modem.unisoc.UnisocSource.likely()) {
                        val reader = ShellUnisocLog(
                            context, runner, onLogs = { raws -> if (raws.isNotEmpty()) onLogs(raws) }, rawDiag = rawDiag, onDiag = { onDiag?.invoke(it) },
                            onReading = { logNews.trySend(Unit) }, node = node,
                        ).also { unisocLog = it }
                        unisocLogJob = launch { reader.run() }
                    }
                    // Motorola: its telephony service, once per watch (a binder call as the shell user: Shizuku only).
                    if (motoJob == null && runner === ShizukuRunner && ShellMoto.likely()) {
                        val reader = ShellMoto(
                            MotorolaService(ShizukuGate), calling = { this@ShellReading.calling() }, logRead = { modemLogRead() },
                        ).also { moto = it }
                        motoJob = launch { reader.run() }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    say("${if (byRoot) "Root's shell" else "Shizuku"} reading failed: ${failure.message ?: failure.javaClass.simpleName}")
                    if (System.currentTimeMillis() - answeredAt >= FRESH_MS) forget()
                }
                // A log still silent this long after opening never reports changes.
                val silent = heard == 0L && System.currentTimeMillis() - followedAt > SILENT_MS
                val pause = (if (silent) POLL_MS else SLOW_POLL_MS) - (System.currentTimeMillis() - started)
                // The registry reflects a change shortly after its log line.
                if (withTimeoutOrNull(pause.coerceAtLeast(POLL_GAP_MS)) { nudges.receive() } != null) delay(SETTLE_MS)
                delay((POLL_GAP_MS - (System.currentTimeMillis() - started)).coerceAtLeast(0))
            }
        } finally {
            tail?.stop()
            ims?.stop()
            ims = null
            pace.leave(onLogs)
            if (samsung != null) onSamsung(false)
            samsung?.stop()
            samsung = null
            oplus?.stop()
            oplus = null
            unisocJob?.cancel()
            unisoc?.stop()
            unisoc = null
            unisocLogJob?.cancel()
            unisocLog?.stop()
            unisocLog = null
            motoOff()
            forget()
            mtk = null
        }
    }

    /** Whether a Samsung modem's own log is read beside this: what the phone's says of a call then waits for it. */
    var besideModemLog: () -> Boolean = { false }

    /** Whether the modem's log is read without root, whichever maker's: Motorola's telephony service is left alone then. */
    var modemLogRead: () -> Boolean = { false }
    private val pace = ModemPace({ besideModemLog() })

    /** The log of Samsung's IMS service, and the process it is of. */
    private var ims: Running? = null
    private var imsOf: Int? = null

    /** Follows the log of the IMS service while it is process [pid]: its SIP messages. Null: not running. */
    private fun followIms(runner: ShellRunner, pid: Int?) {
        if (pid == imsOf && ims?.alive != false) return
        ims?.stop()
        ims = null
        imsOf = pid
        if (pid == null) return
        val since = System.currentTimeMillis()
        val process = runCatching { runner.start(arrayOf("logcat", "-b", "main", "-v", "epoch", "-T", "1", "--pid=$pid")) }.getOrNull() ?: return
        ims = process
        thread(name = "efira-shell-ims-log", isDaemon = true) {
            runCatching {
                process.output.bufferedReader().forEachLine { line ->
                    if (SamsungCallLog.SIP_NAME in line) samsungCalls.sip(line, since, numbers::incrementAndGet)?.let { if (!pace.keeps(it)) onLogs(listOf(it)) }
                }
            }
        }
    }

    /**
     * A [reading] of the modem's own log with what the phone's has of a call: on a Samsung the IMS service is not the
     * modem's, and a call over Wi-Fi leaves nothing in the modem's log.
     */
    fun withCall(reading: Reading): Reading {
        if (reading !is Reading.Cells) return reading
        val past = reading.past.map(::called)
        val shown = called(reading)
        return if (past.isEmpty()) shown else shown.copy(past = past)
    }

    private fun called(reading: Reading.Cells): Reading.Cells {
        val modem = reading.snapshot.source.let { it == SourceKind.QUALCOMM || it == SourceKind.SHANNON }
        val at = pace.reach(if (modem) reading.snapshot.takenAt else 0, samsungCalls::onLine, onLogs)
        if (!modem || !samsungCalls.known) return reading
        return runCatching { samsungCalls.apply(reading, calling(), at) }.getOrDefault(reading)
    }

    /** The modem's messages with the SIP of the phone's own log in its place among them. */
    fun withSip(logs: List<QcLogRaw>): List<QcLogRaw> = pace.among(logs)

    /** The data calls made before the radio log is followed: their QoS is told only then. */
    private suspend fun readPast(runner: ShellRunner) {
        val held = try {
            withTimeoutOrNull(PAST_TIMEOUT_MS) { runner.whole(RadioLog.PAST_CALLS) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }
        val lines = held.orEmpty().lineSequence().mapNotNull(RadioLog::parse).toList()
        ModemJournal.add(if (held == null) "Radio log: its past could not be read" else "Radio log: ${lines.size} lines of data calls from before")
        qos.past(lines)
        nudges.trySend(Unit)
    }

    /** Follows the radio log from now on, on its own thread until the process ends. */
    private fun follow(runner: ShellRunner): Running {
        // On MediaTek also rild's AT-tagged lines, which carry the modem's engineering messages.
        val galaxy = ShellSamsung.likely()
        samsungRrc.clear()
        samsungCalls.clear()
        val process = runner.start(
            when {
                com.efira.app.modem.mtk.MediatekSource.likely() -> RadioLog.COMMAND_WITH_AT
                galaxy -> RadioLog.COMMAND_WITH_SAMSUNG
                else -> RadioLog.COMMAND
            },
        )
        val events = RadioLogEvents()
        thread(name = "efira-shell-radio-log", isDaemon = true) {
            runCatching {
                process.output.bufferedReader().forEachLine { line ->
                    if (ENWINFO in line) {
                        mtk?.onLine(line)
                        return@forEachLine
                    }
                    if (galaxy && SamsungRrcLog.NAME in line && samsungRrc.onLine(line)) return@forEachLine
                    val called = if (galaxy) SamsungCallLog.timeOf(line) else null
                    if (called != null) {
                        if (!pace.keeps(line, called)) samsungCalls.onLine(line)
                        return@forEachLine
                    }
                    // Most lines are long cell lists and signal levels; only the few needed kinds are parsed.
                    if (CARRIERS in line) {
                        heard++
                        RadioLog.parse(line)?.let { carriers[it.phone] = RegistryDump.carriers(it.rest) }
                        nudges.trySend(Unit)
                        return@forEachLine
                    }
                    if (ESTIMATE in line) {
                        heard++
                        RadioLog.parse(line)?.takeIf { !it.request }?.let { estimate ->
                            capacities.log(estimate.phone, estimate.rest)
                            publishStats(setOf(estimate.phone), estimate.at)
                        }
                        return@forEachLine
                    }
                    if (DATA_CALL in line) {
                        heard++
                        RadioLog.parse(line)?.takeIf { it.name in CALLS_TOLD }?.let(qos::on)
                        nudges.trySend(Unit)
                    }
                    if (RadioLogEvents.NAMES.none { it in line }) return@forEachLine
                    val parsed = RadioLog.parse(line) ?: return@forEachLine
                    val raws = events.on(parsed).map { ShellLogs.event(numbers.incrementAndGet(), it.at, it.phone + 1, it.title, it.detail) }
                    if (raws.isNotEmpty()) onLogs(raws)
                }
            }
        }
        return process
    }

    private companion object {
        /** Poll period matching Android's readings, for phones whose radio log is silent. */
        const val POLL_MS = 1_400L

        /** Fallback poll period while the log reports changes, in case a line was missed. */
        const val SLOW_POLL_MS = 10_000L
        const val POLL_TIMEOUT_MS = 8_000L

        /** Minimum gap between two polls, however fast changes come. */
        const val POLL_GAP_MS = 1_000L

        /** Delay from a change's log line until the registry reflects it. */
        const val SETTLE_MS = 250L

        /** A log with no change lines this long after opening never has any (MediaTek's RIL on Android 8). */
        const val SILENT_MS = 15_000L

        /** How long the first reading waits for the registry's first answer. */
        const val FIRST_WAIT_MS = 2_000L

        /** How often Shizuku is checked again while unavailable. */
        const val IDLE_MS = 3_000L

        /** Registry answers older than this are not merged into readings (the registry stopped answering). */
        const val FRESH_MS = 25_000L

        const val CARRIERS = "UNSOL_PHYSICAL_CHANNEL_CONFIG"
        const val DATA_CALL = "DATA_CALL"

        /** The lines with the calls' QoS: a setup's response and the list. */
        val CALLS_TOLD = setOf("SETUP_DATA_CALL", DataCallQos.LIST)

        /** The radio log's past is asked for this long: a slow phone takes 15 s over it. */
        const val PAST_TIMEOUT_MS = 40_000L
        const val PAST_AGAIN_MS = 60_000L

        const val ENWINFO = "+ENWINFO:"

        /** A line with the modem's estimate of the link (UNSOL_LCE_INFO_RECV). */
        const val ESTIMATE = "mDownlinkCapacityKbps="

        /** Name of the shell-user data in the checks and the journal. */
        const val WHAT = "carriers, data calls, events"

        /** Delimiter separating `telephony.registry` and `ril.5ginfo_` in one shell poll. */
        const val RIL_NR_MARK = "===EFIRA_RIL_NR==="
        const val IMS_MARK = "===EFIRA_IMS==="

        /** How often modem activity counters are requested. */
        const val ACTIVITY_MS = 5_000L
    }
}
