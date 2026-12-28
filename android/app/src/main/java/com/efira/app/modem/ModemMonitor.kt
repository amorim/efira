package com.efira.app.modem

import android.provider.Settings as SystemSettings
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.efira.app.BuildConfig
import com.efira.app.core.CellDetails
import com.efira.app.core.CellKey
import com.efira.app.core.Operator
import com.efira.app.core.Settings
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.LogStore
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.log.StoppedRecord
import android.os.Build
import android.os.SystemClock
import java.util.TimeZone
import com.efira.app.modem.qc.QualcommSource
import com.efira.app.modem.qc.RootFailure
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** A cell on air with its match in the imported cell files ([file]) and that cell's azimuth. */
class ResolvedCell(val cell: RadioCell, val azimuth: Azimuth?, val file: FileMatch? = null)

/** Azimuth in degrees, or [com.efira.app.core.FileCell.ALL_ROUND]; [estimated] when computed rather than entered. */
class Azimuth(val degrees: Int, val estimated: Boolean) {
    /** «~120°», «omni». */
    val text: String get() = (if (estimated) "~" else "") + com.efira.app.core.FileCell.directionText(degrees)

    internal companion object {
        /** The file's azimuth of the cell [match] is, else what the phone has worked out ([details]); [network]: for a file that names none. */
        fun of(match: FileMatch?, network: Int?, details: Map<CellKey, CellDetails>): Azimuth? {
            val cell = match?.cell ?: return null
            if (cell.azimuth >= 0) return Azimuth(cell.azimuth, estimated = false)
            if (details.isEmpty() || cell.id < 0) return null
            val key = CellKey(if (cell.mcc >= 0) cell.mcc * 1000 + cell.mnc else network ?: return null, cell.tech, cell.id)
            // The phone keeps a shared cell under the SIM's network, a file may have it under another.
            val worked = details[key] ?: network?.let { details[CellKey(it, cell.tech, cell.id)] }
            return worked?.azimuth?.takeIf { it >= 0 }?.let { Azimuth(it, estimated = true) }
        }
    }
}

class ResolvedSim(
    val sim: SimRadio,
    /** The serving network's operator, not the SIM's issuer. */
    val operator: Operator?,
    val primary: ResolvedCell?,
    val secondary: List<ResolvedCell>,
    val neighbours: List<ResolvedCell>,
)

/** The SIM alone, as a modem without service would give it: no cells, figures or mode. */
fun ResolvedSim.withoutCells(): ResolvedSim =
    ResolvedSim(SimRadio(sim.subscriptionId, sim.slot, sim.carrier, NetworkMode.NONE, emptyList()), operator, null, emptyList(), emptyList())

data class ModemState(
    /** Nothing has been read yet. */
    val waiting: Boolean = true,
    val blocked: Blocked? = null,
    val source: SourceKind? = null,
    val takenAt: Long = 0,
    val sims: List<ResolvedSim> = emptyList(),
    val location: LatLon? = null,
)

/** Reads the modem while [state] is collected and names cells from the imported cell files. */
class ModemMonitor(
    private val context: Context,
    private val settings: Settings,
    private val scope: CoroutineScope,
    private val cellFiles: com.efira.app.core.CellFiles? = null,
) {
    private val android = AndroidSource(context)
    private val qualcomm = QualcommSource(context, memoryDevice = { settings.modemDiagMemoryDevice.value }, rawDiag = { settings.modemRawDiag.value.level })
    private val shannon = com.efira.app.modem.sec.ShannonSource(context, rawDiag = { settings.modemRawDiag.value.level })
    /** Without root on Samsung, and on a Motorola with a Qualcomm modem: the modem's log out of the files of the phone's own logger, read as the shell user. */
    private val samsungLog: com.efira.app.modem.shizuku.SilentLogSource by lazy {
        val raw = { settings.modemRawDiag.value.level }
        val rate = { settings.modemRate.value.ms }
        if (pixelLogHere) com.efira.app.modem.pixel.PixelLogSource(context, scope)
        else if (motoRecorderHere) com.efira.app.modem.moto.MotoLogSource(
            // Its recorder is stopped by MotoRecorder, without Shizuku too.
            com.efira.app.modem.qc.QualcommLogSource(
                context, raw, rate, com.efira.app.modem.qc.QualcommLogSource.watching(context, com.efira.app.modem.moto.MotoRecorder.logs()), stopLogger = {},
            ),
            com.efira.app.modem.moto.MotoRecorder(context, scope), scope,
        )
        else if (xiaomiLogHere) com.efira.app.modem.shizuku.XiaomiLogSource(
            context, com.efira.app.modem.qc.QualcommLogSource(context, raw, rate, xiaomiWay!!.arguments, stopLogger = { com.efira.app.modem.shizuku.XiaomiLog.stop(context) }),
        )
        else if (com.efira.app.modem.sec.ShannonSource.likely()) com.efira.app.modem.sec.ShannonSource.logSource(context, shannon.decoding, raw)
        else com.efira.app.modem.qc.QualcommLogSource(context, raw, rate)
    }
    private val mediatek = com.efira.app.modem.mtk.MediatekSource(context, android, rawDiag = { settings.modemRawDiag.value.level })
    /** Without root: the modem's log out of the files of the phone's logger, read as the shell user. */
    private val mediatekLog = com.efira.app.modem.mtk.MediatekSource(
        context, android, rawDiag = { settings.modemRawDiag.value.level },
        shell = com.efira.app.modem.mtk.MediatekSource.logHelper(context) {
            if (motoLogHere) com.efira.app.modem.moto.MotoExtLog.liveFolder(context).absolutePath else null
        },
        pieceRead = { if (motoLogHere) motoLog.done(it) },
    )
    val remoteMediatek = com.efira.app.remotemtk.RemoteMediatekSource(
        context = context,
        rawDiag = { settings.modemRawDiag.value.level },
    )
    val remoteQualcomm = com.efira.app.remotemodem.RemoteQualcommSource(
        context = context,
        rawDiag = { settings.modemRawDiag.value.level },
        decoder = { decoder },
    )
    /** True while the user has selected a remote Qualcomm wireless device. */
    val remoteQualcommActive: Boolean
        get() = settings.activeRemoteDevice?.type == com.efira.app.remotemodem.RemoteDeviceType.QUALCOMM
    val remoteDevices: StateFlow<List<com.efira.app.remotemodem.RemoteDevice>>
        get() = settings.remoteDevices.state
    val activeRemoteDeviceId: StateFlow<String?>
        get() = settings.activeRemoteDeviceId.state
    fun selectRemoteDevice(id: String?) = settings.activeRemoteDeviceId.set(id)
    /** Active Qualcomm source: the connected remote wireless source when selected, else the local rooted modem. */
    private val qc: QualcommSource
        get() = if (remoteQualcommActive) {
            remoteQualcomm.activeSource ?: throw java.io.IOException("Remote Qualcomm modem is not connected")
        } else {
            qualcomm
        }
    private val qcOrNull: QualcommSource?
        get() = if (remoteQualcommActive) remoteQualcomm.activeSource else qualcomm
    private fun activeFamily(): SourceKind = when (settings.activeRemoteDevice?.type) {
        com.efira.app.remotemodem.RemoteDeviceType.QUALCOMM -> SourceKind.QUALCOMM
        com.efira.app.remotemodem.RemoteDeviceType.MEDIATEK -> SourceKind.MEDIATEK
        null -> familyNow()
    }
    /** Unified live status of whichever remote device is currently active. */
    val remoteStatus: StateFlow<com.efira.app.remotemodem.RemoteModemStatus> = combine(
        settings.remoteDevices.state,
        settings.activeRemoteDeviceId.state,
        remoteQualcomm.status,
        remoteMediatek.status,
    ) { devices, activeId, qcStatus, mtkStatus ->
        val device = activeId?.let { id -> devices.firstOrNull { it.id == id } }
        when (device?.type) {
            com.efira.app.remotemodem.RemoteDeviceType.QUALCOMM -> qcStatus
            com.efira.app.remotemodem.RemoteDeviceType.MEDIATEK -> com.efira.app.remotemodem.RemoteModemStatus.fromMtk(mtkStatus)
            null -> com.efira.app.remotemodem.RemoteModemStatus()
        }
    }.stateIn(scope, SharingStarted.Eagerly, com.efira.app.remotemodem.RemoteModemStatus())
    private val unisoc = com.efira.app.modem.unisoc.UnisocSource(
        context, android, rawDiag = { settings.modemRawDiag.value.level }, rateMs = { settings.modemRate.value.ms },
    )
    private val shannonForcing = com.efira.app.modem.sec.ShannonForcing(
        context, overPort = { menuOverPort() },
        live = object : com.efira.app.modem.sec.ShannonForcing.LiveChannel {
            override fun hold(slot: Int, channel: Int?) = kotlinx.coroutines.runBlocking { shellByRoot.wholeChannel(slot, channel) }
            override fun holds(slot: Int) = shellByRoot.recorded(slot)
            override fun cell(slot: Int, fresh: Boolean) = kotlinx.coroutines.runBlocking { cellsOf(slot, fresh) }
                ?.firstOrNull { it.role == CellRole.PRIMARY }?.let { cell -> cell.arfcn?.let { cell.rat to it } }
        },
        restarting = ::modemRestarting,
        inCall = { SimControl.inCall(context) },
    )

    /** Without root: telephony data read as the shell user via Shizuku. */
    private val shell = com.efira.app.modem.shizuku.ShellReading(
        context, rawDiag = { settings.modemRawDiag.value.level }, rateMs = { settings.modemRate.value.ms },
    ) { reading, layout, got -> mediatek.withEm(reading, layout, got) }

    /** Whichever reads the phone as the shell user now: Shizuku's, or root's on a UNISOC phone. */
    private val shellNow: com.efira.app.modem.shizuku.ShellReading get() = if (unisoc.shell.running) unisoc.shell else shell

    /** Without root: has the modem send its cells at the interval chosen, where it does. */
    private val cellPush = com.efira.app.modem.shizuku.CellPush(
        { settings.modemRate.value.ms }, com.efira.app.modem.shizuku.ShizukuCells(context), shown = { !(samsungLogHere && samsungLog.readsLog) },
    )

    /** The SIMs (subscriptions) whose cells Android has at the interval chosen: the modem sends them by itself. */
    val pushesCells: StateFlow<Set<Int>> get() = cellPush.answers

    /** Without root on Samsung (Android 10+, Shizuku): keeps `*#0011#` alive on an off-screen virtual display. */
    val samsungWindow = com.efira.app.modem.shizuku.ServiceModeWindow(
        context,
        stored = object : com.efira.app.modem.shizuku.ServiceModeWindow.Stored {
            override var on: Boolean
                get() = settings.samsungServiceMode.value
                set(value) = settings.samsungServiceMode.set(value)
            override var sim: Int
                get() = settings.samsungServiceModeSim.value
                set(value) = settings.samsungServiceModeSim.set(value)
        },
        reader = { shell.samsungReading() },
        onOpened = { android.nudge() },
        scope = scope,
    )

    /** The SIM [samsungWindow] is to read: 1, 2, or 0 for the one on the pages. */
    val serviceModeSim: StateFlow<Int> get() = settings.samsungServiceModeSim.state

    init {
        shell.onSamsung = { reads -> if (reads) samsungWindow.wake() else samsungWindow.rest() }
        shell.samsungSlot = { samsungWindow.openOn }
        shell.calling = { android.inCall }
        shell.modemLogRead = { readsWithoutRoot }
        unisoc.shell.calling = { android.inCall }
        shell.onSamsungScreen = { android.nudge() }
    }

    /** Whether the modem's log can be had without root on this phone ([Settings.modemMtkLog]). */
    val mediatekLogHere: Boolean by lazy { com.efira.app.modem.mtk.MediatekSource.loggerHere(context) }
    val mediatekLogState: StateFlow<com.efira.app.modem.mtk.MediatekSource.LogState> by lazy {
        if (!motoLogHere) mediatekLog.logState
        else combine(mediatekLog.logState, motoLog.problem) { reader, why ->
            if (why == null || reader == com.efira.app.modem.mtk.MediatekSource.LogState.Off || reader == com.efira.app.modem.mtk.MediatekSource.LogState.NoShizuku) reader
            else com.efira.app.modem.mtk.MediatekSource.LogState.Problem(why)
        }.stateIn(scope, SharingStarted.Eagerly, com.efira.app.modem.mtk.MediatekSource.LogState.Off)
    }

    /** Whether Samsung's own Silent log can be read without root here ([Settings.modemSamsungLog]). */
    /** A Motorola with a Qualcomm modem: read the way of [samsungLogHere], out of its own recorder's files. */
    val motoRecorderHere: Boolean by lazy { com.efira.app.modem.moto.MotoRecorder.available(context) }
    /** A Xiaomi with a Qualcomm modem: the same way, its logger told as Samsung's. */
    private val xiaomiWay by lazy { com.efira.app.modem.shizuku.XiaomiLog.way(context) }
    val xiaomiLogHere: Boolean get() = xiaomiWay != null

    /** That logger where only the dialer's code turns it on and off; null elsewhere. */
    private val loggerDial by lazy {
        if (!dialsLogger) null
        else com.efira.app.modem.shizuku.LoggerDial(context) {
            scope.launch(Dispatchers.Main) { Toast.makeText(context, com.efira.app.R.string.logger_dial_star, Toast.LENGTH_LONG).show() }
        }
    }

    /** The logger is turned on and off through the dialer: said beforehand, as it comes up over the app. */
    val dialsLogger: Boolean get() = xiaomiWay == com.efira.app.modem.shizuku.XiaomiLog.Way.DIAL

    /** The dialer is open to turn the logger on or off. */
    val loggerDialing: StateFlow<Boolean> get() = loggerDial?.dialing ?: MutableStateFlow(false)

    /** It is on, and to be started anew for the raw log's other level. */
    val loggerRedial: StateFlow<Boolean> get() = samsungLog.redial

    /** Once for each opening of the app, and when its reading is switched on: [dialByItself]. */
    @Volatile
    private var dialDue = true

    @Volatile
    private var dialAsked = false

    /** Reading that log has just been switched on by the user: the dialer's code is sent without another tap. */
    fun dialWhenReady() {
        dialAsked = true
        dialDue = true
    }

    /** One restart for each change of the level: the button is there for the next. */
    @Volatile
    private var redialed = false

    /**
     * The app is in front, and the logger [waits] for the code or is to be started [anew]: it is sent by itself where that has gone
     * without the user's hand before.
     */
    fun dialByItself(waits: Boolean, anew: Boolean) {
        val dial = loggerDial ?: return
        val first = anew && !redialed
        redialed = anew
        if (anew) {
            if (first && dial.byItself) startDialedLogger()
            return
        }
        if (!waits || !dialDue || !(dialAsked || dial.byItself)) return
        startDialedLogger()
    }

    /** Starts it by the dialer's code, or has it take what is wanted of it now, and comes back to the app. */
    fun startDialedLogger() {
        val dial = loggerDial ?: return
        dialDue = false
        dialAsked = false
        scope.launch { dial.turn(on = true, anew = samsungLog.redial.value) }
    }

    /** Stops it the same way, where it records for this app. */
    fun stopDialedLogger() {
        val dial = loggerDial?.takeIf { samsungLog.records } ?: return
        scope.launch { dial.turn(on = false) }
    }

    /**
     * [stopDialedLogger] as the app closes; [then] closes it, at once where there is nothing to stop or it stops without the app.
     * Null: the app is being closed already (from the recent apps).
     */
    fun leaveDialedLogger(then: (() -> Unit)?) {
        dialDue = true
        val dial = loggerDial?.takeIf { samsungLog.records }
        if (dial == null) {
            then?.invoke()
            return
        }
        val stopping = kotlin.concurrent.thread(name = "efira-logger-stop") {
            val left = dial.stopAndLeave()
            if (then != null) scope.launch(Dispatchers.Main) {
                if (!left) dial.turn(on = false, back = false)
                then()
            }
        }
        if (then == null) stopping.join(LEAVE_MS)
    }
    /** A Pixel with an Exynos modem: switched the same way, its signalling comes out of bug reports and its figures stay Android's. */
    val pixelLogHere: Boolean by lazy { com.efira.app.modem.pixel.PixelLog.available() }
    private val pixelLog get() = if (pixelLogHere) samsungLog as? com.efira.app.modem.pixel.PixelLogSource else null

    /** Whether the messages are looked at: a Pixel's are then asked for as fast as they come. */
    fun watchSignalling(on: Boolean) {
        pixelLog?.watched = on
    }

    /** A page lies over the messages: [watchSignalling] rests. */
    fun coverSignalling(on: Boolean) {
        pixelLog?.covered = on
    }
    fun pixelReport(): String? = pixelLog?.report()
    val samsungLogHere: Boolean by lazy { com.efira.app.modem.shizuku.SamsungSilentLog.available(context) || motoRecorderHere || xiaomiLogHere || pixelLogHere }

    /** That logger is not Samsung's: the pages name it otherwise. */
    val phoneLoggerHere: Boolean get() = motoRecorderHere || xiaomiLogHere || pixelLogHere
    val samsungLogState: StateFlow<com.efira.app.modem.shizuku.SamsungSilentLog.State> get() = samsungLog.logState

    /** The same where Motorola's log service hands it out ([MotoExtLog]): that logger has no app of its own there. */
    val motoLogHere by lazy {
        !mediatekLogHere && com.efira.app.modem.mtk.MediatekSource.likely() && com.efira.app.modem.moto.MotoExtLog.available(context)
    }
    internal val motoLog by lazy { com.efira.app.modem.moto.MotoExtLog(context, scope, busy = { android.inCall.isNotEmpty() }, rateMs = { settings.modemRate.value.ms }, nudge = android::nudge) }

    private val awaitsShizuku = com.efira.app.modem.shizuku.ShizukuAway {
        ModemJournal.add("The modem's log without root waits for Shizuku: ${com.efira.app.modem.shizuku.ShizukuAccess.summary(context)}")
    }

    /** The modem's log is wanted without root, and Shizuku, which it is read through, is not running or does not let the app in. */
    val shizukuAway: StateFlow<Boolean> get() = awaitsShizuku.shown
    fun putOffShizuku() = awaitsShizuku.putOff()

    /** Meanwhile the phone's logger may go on with a recording this app began; stopped at the person's word. */
    val loggerGoesOn: StateFlow<Boolean> get() = mediatekLog.loggerGoesOn
    fun stopLogger() { scope.launch(Dispatchers.IO) { mediatekLog.stopLogger() } }

    private suspend fun watchShizuku() {
        val waits = when {
            samsungLogHere -> combine(samsungLogState, settings.modemSamsungLog.state) { state, on ->
                com.efira.app.modem.shizuku.ShizukuAway.waits(on, state == com.efira.app.modem.shizuku.SamsungSilentLog.State.Off, state == com.efira.app.modem.shizuku.SamsungSilentLog.State.NoShizuku)
            }
            mediatekLogHere || motoLogHere -> combine(mediatekLogState, settings.modemMtkLog.state) { state, on ->
                com.efira.app.modem.shizuku.ShizukuAway.waits(on, state == com.efira.app.modem.mtk.MediatekSource.LogState.Off, state == com.efira.app.modem.mtk.MediatekSource.LogState.NoShizuku)
            }
            else -> return
        }
        awaitsShizuku.follow(waits)
    }

    /**
     * How the modem itself can be read here without root; null where only Android's readings are to be had, and until that
     * is looked up: it may start a process.
     */
    val noRootWay: StateFlow<com.efira.app.modem.shizuku.NoRootWay?> by lazy {
        family.map { now ->
            com.efira.app.modem.shizuku.NoRootWay.of(
                unisoc = now == SourceKind.UNISOC,
                mediatekLog = mediatekLogHere,
                mediatekApp = { com.efira.app.modem.mtk.MediatekSource.loggerScreen(context) != null },
                samsungLog = samsungLogHere,
                serviceMode = samsungWindow::available,
                motoLog = motoLogHere,
            )
        }.flowOn(Dispatchers.IO).stateIn(scope, SharingStarted.Lazily, null)
    }

    /** Samsung's one-time code has been taken: its logger is started at once. */
    fun startSamsungLog() = samsungLog.startLogAgain()

    /** How the recorder of a Motorola or a Xiaomi keeps up, for the debug archive. */
    fun loggerPace(): String? = if (!phoneLoggerHere) null else (samsungLog as? com.efira.app.modem.moto.MotoLogSource)?.paceReport()
        ?: (samsungLog as? com.efira.app.modem.shizuku.XiaomiLogSource)?.paceReport()

    val mediatekFilter: StateFlow<com.efira.app.modem.mtk.LogFilter> get() = mediatekLog.filterState
    val mediatekNvram: StateFlow<com.efira.app.modem.mtk.LogFilter.Nvram> get() = mediatekLog.nvramWay

    /** The logger's app was opened after it had not answered: the log is asked for again. */
    fun askMediatekLogger() = mediatekLog.askLogger()

    /** More engineering messages of a Helio, for one question of its logger. */
    fun orderMediatekReports() = mediatekLog.orderReports()

    /** The modem's own figures come without root: what needs root's access to the modem stays with the shell user. */
    val readsWithoutRoot: Boolean get() = mediatekLog.readsLog || (samsungLogHere && samsungLog.readsLog)

    /** Status line of shell-user reading; null if never tried (root reading is on). */
    /** What Motorola's telephony service said lately, for the debug archive; null while it is not read. */
    fun motoReport(): String? = shell.motoReport()

    val shellStatus: String? get() = shellNow.let { shell -> listOfNotNull(shell.status, shell.mtkStatus, shell.samsungStatus, samsungWindow.status, shell.oplusStatus, shell.motoStatus, shell.unisocStatus, shell.unisocLogStatus, shell.rilNrStatus) }.joinToString("; ").ifEmpty { null }

    /**
     * True when L1 carrier figures are read the shell user's way for every SIM (MediaTek RIL, UNISOC AT or its log, by root
     * too). Samsung's service mode reads one SIM ([samsungWindow]).
     */
    val shellL1: Boolean get() = shell.mtkOn || shellNow.unisocOn || unisoc.readsRing

    /** What following UNISOC's logger last came to, in the reader's words; null before its first try. */
    val unisocLogStatus: String? get() = shellNow.unisocLogStatus

    /** True while the shell follows a UNISOC modem log: its RRC and NAS messages fill the Signalling page. */
    val shellSignalling: Boolean get() = shellNow.unisocLogLive

    /** RRC and NAS messages come beside Android's figures. */
    val messagesWithoutRoot: Boolean get() = shellSignalling || pixelLog?.reads == true

    /** Bands seen in readings; without root, the only hint of the modem's bands. */
    private val seenBands = SeenBands(context)

    /** LTE and NR channels seen per network: a band lock on MediaTek without root lists them. */
    private val seenChannels = SeenChannels(context)

    /** Forcing without root: telephony calls as the shell user via Shizuku (Android 11+). */
    val shizuku = com.efira.app.modem.shizuku.ShizukuForcing(context, scope, seenBands, seenChannels) { slot, fresh -> cellsOf(slot, fresh) }

    /**
     * Forcing on rooted Shannon phones without the menu ([menuless]) and on rooted UNISOC phones ([rootShellForcing]): the
     * no-root path, with root's shell user.
     */
    private val shellByRoot by lazy {
        com.efira.app.modem.shizuku.ShizukuForcing(context, scope, seenBands, seenChannels, { slot, fresh -> cellsOf(slot, fresh) }, com.efira.app.modem.shizuku.RootLender, unisoc.bridge)
    }

    /** True once a non-Pixel Shannon modem reports no engineering menu (Pixels always have one). Kept per process. */
    private val menuless = MutableStateFlow(false)

    /** Forcing goes through Android's radio interface despite root ([shellByRoot]). */
    val forcingByAndroid: StateFlow<Boolean> get() = menuless

    /**
     * The menu over the diagnostic port is not one the app knows (NoMenu with [menuOverPort] on): Forcing keeps to
     * Android's radio interface despite the switch. Kept per process.
     */
    @Volatile
    private var portMenuUnknown = false

    /**
     * [menuless] as it holds now: with the menu over the diagnostic port ([menuOverPort]) the menu is there after all,
     * so the flag is cleared and Forcing goes through it, unless that menu proved unknown ([portMenuUnknown]).
     */
    private fun menulessNow(): Boolean {
        if (menuless.value && menuOverPort() && !portMenuUnknown) menuless.value = false
        return menuless.value
    }

    /**
     * The Shannon menu goes over the diagnostic port: switched on ([Settings.shannonMenuOverPort]) where it is offered.
     * A value restored from another phone's settings file does not count where the switch is not shown.
     */
    private fun menuOverPort(): Boolean = settings.shannonMenuOverPort.value && com.efira.app.modem.sec.ShannonForcing.portOffered

    /** Forcing's radio-interface path: Shizuku's, or root's without the menu or on UNISOC. */
    private val shellForcing: com.efira.app.modem.shizuku.ShizukuForcing
        get() = if (rootShellForcing(menuless.value, forcingViaShizuku) { familyNow() }) shellByRoot else shizuku

    /** Radio-interface Forcing state for the debug archive. */
    fun shellForcingDiagnostics(): String = shizuku.diagnostics() + when {
        shellForcing === shellByRoot -> "\n" + shellByRoot.diagnostics()
        // A rooted non-Pixel Shannon phone not known to be menuless: add root shell's summary anyway.
        rootAccess.value == com.efira.app.modem.qc.RootAccess.GRANTED && com.efira.app.modem.sec.ShannonSource.likely() && !com.efira.app.modem.sec.ShannonNv.pixel ->
            "\nForcing did not go through root's shell in this run of the app.\n" + com.efira.app.modem.shizuku.RootLender.summary(context) + "\n"
        else -> ""
    }

    /** A SIM's latest cells, or with [fresh] the next reading's (null after [FRESH_CELLS_MS]); slot from 0. */
    private suspend fun cellsOf(slot: Int, fresh: Boolean): List<RadioCell>? {
        fun ModemState.of() = sims.firstOrNull { it.sim.slot == slot }?.sim?.cells
        if (!fresh) return state.value.of()
        val asked = System.currentTimeMillis()
        return kotlinx.coroutines.withTimeoutOrNull(FRESH_CELLS_MS) { state.first { it.takenAt >= asked && !it.waiting } }?.of()
    }

    /** Forcing goes through Shizuku: the modem is read without root, or root is missing or found no modem. */
    val forcingViaShizuku: Boolean get() = !forcibleWithRoot(state.value.source)

    /** Root holds a Pixel's MediaTek modem without reading it: Android or Shizuku read, Forcing uses root. */
    val heldByRoot: Boolean get() = mediatek.heldOnly && rootAccess.value == com.efira.app.modem.qc.RootAccess.GRANTED

    /** Whether Forcing uses root while the modem is read from [source] ([forcesByRoot]). */
    fun forcibleWithRoot(source: SourceKind?): Boolean =
        remoteQualcommActive || forcesByRoot(source, readsWithoutRoot, heldByRoot, rootAccess.value == com.efira.app.modem.qc.RootAccess.GRANTED, rootProblem.value?.reason)

    /** Other modem queries go through the shell user: without root, or beside [heldByRoot] with Shizuku. */
    private val throughShell: Boolean get() = !remoteQualcommActive && (forcingViaShizuku || heldByRoot && com.efira.app.modem.shizuku.ShizukuAccess.allowed())

    val decoder = com.efira.app.modem.asn1.MessageDecoder { context.assets.open(it) }

    /** The bands the modem's hardware has, by technology ("lte" → 1, 3, 7…); empty until read with root. */
    val hardwareBands: Map<String, List<Int>> get() = qcOrNull?.hardwareBands.orEmpty()

    val logs = LogStore(context)

    /** The session being recorded (or the last one); its log gets readings (raw with root), signalling and location. */
    val session: StateFlow<ModemSession?> get() = live
    private val live = MutableStateFlow<ModemSession?>(null)

    /** Bumped whenever the session takes something in. */
    val revision: StateFlow<Long> get() = changes
    private val changes = MutableStateFlow(0L)

    /** Each network's gNB ID length, learned from NCIs and SIB1s (live or from logs). */
    val gnbLengths = GnbLengths(context)

    /** Interprets readings and logs; shared across sessions so a new log keeps the known bearers. */
    private val processor = ModemProcessor(decoder, gnbLengths, com.efira.app.modem.qc.TddAdvanceMemory(context).advance())
    private val sessionLock = Any()

    /** Set by [halt]; declared before [state], whose initializer reads it. */
    private val halted = MutableStateFlow(false)

    /** Band combinations the modem last wrote per slot (Qualcomm with root; MediaTek, [mediatekCombos]), kept on disk. */
    val combos: StateFlow<Map<Int, com.efira.app.modem.qc.CaComboSet>> get() = caught
    private val caught = MutableStateFlow<Map<Int, com.efira.app.modem.qc.CaComboSet>>(emptyMap())
    private val localComboCatcher = com.efira.app.modem.qc.CaComboCatcher(File(context.filesDir, "modem"))
    private val remoteComboCatchers = java.util.concurrent.ConcurrentHashMap<String, com.efira.app.modem.qc.CaComboCatcher>()
    private fun activeComboCatcher(): com.efira.app.modem.qc.CaComboCatcher {
        val id = settings.activeRemoteDeviceId.value?.takeIf { it.isNotEmpty() } ?: return localComboCatcher
        val safe = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return remoteComboCatchers.getOrPut(safe) {
            com.efira.app.modem.qc.CaComboCatcher(File(context.filesDir, "modem/remote_$safe"))
        }
    }

    /** MediaTek: what of the modem's log its combinations are read from, and how far that is known. */
    val mediatekCombos = com.efira.app.modem.mtk.MtkComboLists(context, scope) { found -> caught.update { it + found } }

    /** Reads the modem's database for [mediatekCombos], unless that was done on this firmware. */
    fun readMediatekCombos() = mediatekCombos.read(mediatekNow)

    init {
        val signals: (List<com.efira.app.modem.qc.QcLogRaw>) -> Unit = { raws ->
            if (raws.isNotEmpty()) {
                sessionFor(raws.last().at).addSignals(raws)
                changes.update { it + 1 }
                activeComboCatcher().on(raws)?.let { caught.value = it }
            }
        }
        scope.launch(Dispatchers.IO) {
            val known = runCatching { activeComboCatcher().known() }.getOrDefault(emptyMap())
            caught.update { now -> known + now }
        }
        if (com.efira.app.modem.mtk.MediatekSource.likely()) scope.launch(Dispatchers.IO) { mediatekCombos.recall() }
        mediatek.combos = mediatekCombos
        mediatekLog.combos = mediatekCombos
        scope.launch(Dispatchers.IO) { watchShizuku() }
        scope.launch(Dispatchers.IO) { if (motoLogHere && !settings.modemMtkLog.value) com.efira.app.modem.moto.MotoExtLog.endLeft(context) }
        scope.launch(Dispatchers.IO) { if (motoRecorderHere && !settings.modemSamsungLog.value) com.efira.app.modem.moto.MotoRecorder.endLeft(context) }
        qualcomm.onLogs = signals
        shannon.onLogs = signals
        // Raw diagnostics (Settings.modemRawDiag) go into the current log in chunks of their own.
        val raw: (com.efira.app.modem.log.DiagRecord) -> Unit = { record -> sessionFor(record.at).addDiag(record) }
        qualcomm.onDiag = raw
        shannon.onDiag = raw
        if (samsungLogHere) {
            samsungLog.onLogs = { raws -> signals(shell.withSip(raws)) }
            shell.besideModemLog = { samsungLog.readsLog }
            samsungLog.onDiag = raw
        }
        mediatek.onDiag = raw
        mediatek.onLogs = signals
        mediatekLog.onDiag = raw
        mediatekLog.onLogs = signals
        remoteMediatek.onDiag = raw
        remoteMediatek.onLogs = signals
        remoteQualcomm.onDiag = raw
        remoteQualcomm.onLogs = signals
        unisoc.shell.onLogs = signals
        unisoc.shell.onDiag = raw
        shell.onLogs = signals
        shell.onDiag = raw
        android.extras.onLogs = signals
        // With the shell user reading too, events and connections come from the radio log instead.
        android.extras.quiet = { shell.active || unisoc.shell.active }
        // Journal lines go into the current log, unless it is idle past IDLE_SPLIT_MS: then into the next one.
        ModemJournal.attach { line ->
            val session = synchronized(sessionLock) { live.value }?.takeIf { line.at - it.lastAt < IDLE_SPLIT_MS }
            session?.addApp(line.at, line.slot, line.text)
            if (session != null) changes.update { it + 1 }
            session != null
        }
    }

    /** Runs [block], an on-demand modem read, journaling a failure so a shared log shows it. */
    private suspend fun <T> journaled(what: String, slot: Int = -1, block: suspend () -> T): T = try {
        block()
    } catch (failure: Exception) {
        if (failure !is kotlinx.coroutines.CancellationException) ModemJournal.add("$what failed: ${failure.message ?: failure.javaClass.simpleName}", slot)
        throw failure
    }

    /** The session for data at [at]; a new log after a long pause or on a near-full heap ([heapShort]). */
    private fun sessionFor(at: Long): ModemSession = synchronized(sessionLock) {
        val current = live.value
        val going = current?.takeIf { at - it.lastAt < IDLE_SPLIT_MS }
        val short = going?.let { heapShort(at, it) }
        if (going != null && short == null) return going
        // After a restart for an update ([handOver]), the first log continues the one before.
        val after = if (going == null) logs.goesOn(at) else null
        val file = when {
            going != null -> logs.nextSession(going.file, at)
            after != null -> logs.nextSession(after.first, at)
            else -> logs.newSession(at)
        }
        val fresh = ModemSession.live(file, logMeta(at), processor, shannon.decoding)
        shell.logBegan()
        unisoc.shell.logBegan()
        android.extras.logBegan()
        lastPlace?.takeIf { at - lastPlaceAt < PLACE_FRESH_MS }?.let { fresh.addPlace(at, it) }
        // Journal lines from before this log (a helper starts before the first reading).
        for (line in ModemJournal.drain()) fresh.addApp(line.at, line.slot, line.text)
        if (going != null) {
            going.addApp(at, -1, "The log goes on in «${file.nameWithoutExtension}»: the app's memory is nearly full ($short)")
            fresh.addApp(at, -1, "The log goes on from «${going.file.nameWithoutExtension}»: the app's memory was nearly full ($short)")
        }
        after?.let { (before, why) -> fresh.addApp(at, -1, "The log goes on from «${before.nameWithoutExtension}», which ended for $why") }
        heapFull = null
        live.value = fresh
        scope.launch(Dispatchers.IO) {
            current?.let(::closeLog)
            runCatching { logs.prune() }
        }
        fresh
    }

    /** Closes [session] and frees its file for [logs] to prune, pack or move (read under [saveSession]'s lock). */
    private fun closeLog(session: ModemSession) {
        runCatching { session.close() }
        synchronized(sessionLock) { logs.closed(session.file) }
    }

    private val heap = com.efira.app.modem.log.HeapWatch()

    /** When [heapShort] last checked the heap, and its finding for the current log (under the session lock). */
    private var heapCheckedAt = 0L
    private var heapFull: String? = null

    /**
     * Heap use, when nearly full ([com.efira.app.modem.log.HeapWatch]) after [SHORTEST_SPLIT_MS] of log: a new log then
     * takes over and the old one's lists (5–12 MB an hour) are freed. Checked every [HEAP_CHECK_MS] in the background,
     * as it may trigger a GC; the result applies from the next reading.
     */
    private fun heapShort(at: Long, current: ModemSession): String? {
        heapFull?.let { return it }
        if (at - current.firstAt < SHORTEST_SPLIT_MS || at - heapCheckedAt < HEAP_CHECK_MS) return null
        heapCheckedAt = at
        scope.launch(Dispatchers.Default) {
            val full = heap.full() ?: return@launch
            synchronized(sessionLock) { if (live.value === current) heapFull = full }
        }
        return null
    }

    private fun logMeta(at: Long): LogMeta {
        fun known(value: String?) = value?.trim()?.takeIf { it.isNotEmpty() && it != Build.UNKNOWN }
        val chip = if (Build.VERSION.SDK_INT >= 31) listOfNotNull(known(Build.SOC_MANUFACTURER), known(Build.SOC_MODEL)).joinToString(" ").ifEmpty { null } else null
        return LogMeta(
            startedAt = at, app = BuildConfig.VERSION_NAME, device = "${Build.MANUFACTURER} ${Build.MODEL}", android = Build.VERSION.SDK_INT,
            zone = TimeZone.getDefault().id, commit = BuildConfig.COMMIT, chip = chip ?: known(Build.HARDWARE),
            baseband = known(Build.getRadioVersion()), firmware = known(Build.DISPLAY), fingerprint = known(Build.FINGERPRINT),
            helpers = helperVersions,
        )
    }

    val helperVersions: Map<String, String> get() = qualcomm.helperVersions + ("sdm" to com.efira.app.modem.sec.ShannonSource.HELPER_VERSION) +
        ("qclog" to com.efira.app.modem.qc.QualcommLogSource.HELPER_VERSION) +
        ("mtk" to com.efira.app.modem.mtk.MediatekSource.HELPER_VERSION) +
        ("unisoc" to com.efira.app.modem.unisoc.UnisocSource.HELPER_VERSION)

    val phonePlace = PhonePlace(context, settings.gpsGuard.state)

    /** Last fix and its time; a new log starts with it while fresh. */
    @Volatile
    private var lastPlace: LatLon? = null
    @Volatile
    private var lastPlaceAt = 0L

    /** Logs every fix; the map places each reading at the last fix before it. */
    private fun recordPlace(place: LatLon?) {
        if (place == null) return
        val at = System.currentTimeMillis()
        lastPlace = place
        lastPlaceAt = at
        live.value?.addPlace(at, place)
    }

    /** Fixes within [PLACE_STEP_M] are one place for [state]; the log still gets each ([recordPlace]). */
    private fun samePlace(old: LatLon?, new: LatLon?): Boolean =
        old != null && new != null && Geo.distance(old.lat, old.lon, new.lat, new.lon) < PLACE_STEP_M

    /** Data SIM last written to [dataNotedIn]: slot (-1: none), mobile data on. */
    private var dataNoted: Pair<Int, Boolean>? = null
    private var dataNotedIn: ModemSession? = null
    private var dataCheckedAt = 0L
    private val dataNumbers = java.util.concurrent.atomic.AtomicLong()

    /**
     * Logs the data SIM and mobile data state ([com.efira.app.modem.qc.DataSimLog]) at the start and on change, checked
     * at most every [DATA_CHECK_MS], so a replay shows the SIM of its day.
     */
    private fun noteDataSim(session: ModemSession, at: Long) {
        if (session === dataNotedIn && at - dataCheckedAt < DATA_CHECK_MS) return
        dataCheckedAt = at
        val now = runCatching {
            val sub = SubscriptionManager.getDefaultDataSubscriptionId()
            if (sub == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return@runCatching -1 to false
            val on = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(sub)?.isDataEnabled ?: false
            SimSlots.slot(context, sub) to on
        }.getOrNull() ?: return
        if (session === dataNotedIn && now == dataNoted) return
        dataNotedIn = session
        dataNoted = now
        session.addSignals(listOf(com.efira.app.modem.qc.ShellLogs.dataSim(dataNumbers.incrementAndGet(), at, now.first + 1, now.second)))
    }

    /** IMS voice registration last written to [imsNotedIn], by slot. */
    private val imsNoted = HashMap<Int, ImsVoice?>()
    private var imsNotedIn: ModemSession? = null
    private var imsCheckedAt = 0L

    /**
     * Logs each SIM's IMS voice registration ([com.efira.app.modem.qc.ImsVoiceLog]) at the start and on change, checked
     * at most every [IMS_CHECK_MS], whatever reads the modem: two binder calls a SIM, no root needed.
     */
    private fun noteImsVoice(session: ModemSession, at: Long, sims: List<SimRadio>) {
        if (session === imsNotedIn && at - imsCheckedAt < IMS_CHECK_MS) return
        imsCheckedAt = at
        if (session !== imsNotedIn) {
            imsNoted.clear()
            imsNotedIn = session
        }
        val logs = sims.filter { it.slot >= 0 }.mapNotNull { sim ->
            val now = ImsVoice.read(context, sim.subscriptionId, sim.slot)
            if (sim.slot in imsNoted && imsNoted[sim.slot] == now) return@mapNotNull null
            imsNoted[sim.slot] = now
            com.efira.app.modem.qc.ShellLogs.imsVoice(dataNumbers.incrementAndGet(), at, sim.slot + 1, now, told = ImsVoice.readable)
        }
        if (logs.isNotEmpty()) session.addSignals(logs)
    }

    /** Networks last written to [networksNotedIn], by slot. */
    private val networksNoted = HashMap<Int, AndroidNetwork>()
    private var networksNotedIn: ModemSession? = null
    private var networksCheckedAt = 0L

    /**
     * Logs what Android says of each SIM's network ([com.efira.app.modem.qc.AndroidNetLog]) at the start and on change,
     * beside the root sources that read nothing from Android: roaming, a network chosen by hand, and what the network
     * told at a registration the log has not seen.
     */
    private fun noteNetworks(session: ModemSession, at: Long, snapshot: RadioSnapshot) {
        if (snapshot.source != SourceKind.QUALCOMM && snapshot.source != SourceKind.SHANNON) return
        if (session === networksNotedIn && at - networksCheckedAt < NETWORK_CHECK_MS) return
        networksCheckedAt = at
        if (session !== networksNotedIn) {
            networksNoted.clear()
            networksNotedIn = session
        }
        val sims = snapshot.sims.filter { it.slot >= 0 && it.subscriptionId >= 0 }.map { AndroidExtras.Sim(it.subscriptionId, it.slot, it.primary) }
        val logs = android.extras.networks(sims).mapNotNull { (slot, now) ->
            if ((networksNoted.put(slot, now) ?: AndroidNetwork()) == now) null
            else com.efira.app.modem.qc.ShellLogs.network(dataNumbers.incrementAndGet(), at, slot + 1, now)
        }
        if (logs.isNotEmpty()) session.addSignals(logs)
    }

    /** Data connections last written to [linksNotedIn], by slot, as Android gives them to any app. */
    private val linksNoted = java.util.concurrent.ConcurrentHashMap<Int, List<DataLink>>()
    private var linksNotedIn: ModemSession? = null
    private var linksCheckedAt = 0L

    /**
     * Logs a SIM's data connections ([com.efira.app.modem.qc.ShellLinks]) while it is on 5G SA, from when NAS has named no
     * PDU session: the modem logs no 5G NAS, or the SIM registered before the app listened. Only for the root sources that
     * read nothing from Android. Android hides the DNN from apps, so each change is looked up once in telephony's
     * registry with root.
     */
    private fun noteLinks(session: ModemSession, at: Long, snapshot: RadioSnapshot) {
        if (snapshot.source != SourceKind.QUALCOMM && snapshot.source != SourceKind.SHANNON) return
        if (session === linksNotedIn && at - linksCheckedAt < LINKS_CHECK_MS) return
        linksCheckedAt = at
        if (session !== linksNotedIn) {
            linksNoted.clear()
            linksNotedIn = session
        }
        // Off 5G SA they are no longer followed, and would stay as they were.
        val left = snapshot.sims.filter { sim -> sim.primary?.rat != Rat.NR && linksNoted.remove(sim.slot)?.isNotEmpty() == true }
        if (left.isNotEmpty()) session.addSignals(left.map { com.efira.app.modem.qc.ShellLogs.links(dataNumbers.incrementAndGet(), at, it.slot + 1, emptyList()) })
        // Connections once told of are followed on: NAS may have named only one of them.
        val sims = snapshot.sims.filter {
            it.slot >= 0 && it.primary?.rat == Rat.NR && (processor.sessionsOf(it.slot)?.pduSessions.isNullOrEmpty() || !linksNoted[it.slot].isNullOrEmpty())
        }
        if (sims.isEmpty()) return
        val all = android.extras.connections()
        val changed = sims.mapNotNull { sim ->
            val now = all[sim.subscriptionId].orEmpty()
            if (linksNoted.put(sim.slot, now) == now) null else sim.slot to now
        }
        if (changed.isEmpty()) return
        fun log(links: List<Pair<Int, List<DataLink>>>, time: Long) =
            session.addSignals(links.map { (slot, list) -> com.efira.app.modem.qc.ShellLogs.links(dataNumbers.incrementAndGet(), time, slot + 1, list) })
        log(changed, at)
        val unnamed = changed.filter { (_, links) -> links.isNotEmpty() }
        if (unnamed.isEmpty() || rootAccess.value != com.efira.app.modem.qc.RootAccess.GRANTED) return
        scope.launch(Dispatchers.IO) {
            val text = com.efira.app.modem.qc.RootShell.run(com.efira.app.modem.shizuku.RegistryDump.COMMAND, REGISTRY_WAIT_MS)?.takeIf { it.code == 0 }?.out ?: return@launch
            val phones = runCatching { com.efira.app.modem.shizuku.RegistryDump.parse(text) }.getOrNull() ?: return@launch
            // Connections that changed meanwhile are looked up on their own.
            val named = unnamed.mapNotNull { (slot, links) ->
                links.namedBy(phones[slot]?.links.orEmpty()).takeIf { it != links && linksNoted[slot] == links }?.let { slot to it }
            }
            if (named.isEmpty()) return@launch
            log(named, System.currentTimeMillis())
            changes.update { it + 1 }
        }
    }

    private val pace = ReadingPace()

    /** How far apart new figures really come ([ReadingPace]). */
    val stepMs: StateFlow<Long?> get() = pace.stepMs

    /** Logs [reading] and returns it as the session shows it. */
    private fun record(reading: Reading): Reading {
        pace.saw(reading)
        var shown = reading
        when (reading) {
            is Reading.Cells -> {
                seenBands.add(reading.snapshot.sims.flatMap { it.cells })
                seenChannels.add(reading.snapshot.sims)
                val at = reading.snapshot.takenAt
                // Every reading is logged, even one right after another ([ModemSession.addReading] says why).
                val session = sessionFor(at)
                for (before in reading.past) session.addPast(before, at)
                shown = if (reading.held && session.lastReadingAt != null) session.shown(reading) else session.addReading(reading.copy(past = emptyList()))
                if (settings.activeRemoteDevice == null) {
                    noteDataSim(session, at)
                    noteImsVoice(session, at, reading.snapshot.sims)
                    noteNetworks(session, at, reading.snapshot)
                }
                noteLinks(session, at, reading.snapshot)
                if (reading.raw != null && session.sampleDue(at)) scope.launch(Dispatchers.IO) { sampleRaws(session) }
            }
            // A stop is noted only in a running session; it never starts one.
            is Reading.Stopped -> {
                val at = System.currentTimeMillis()
                live.value?.takeIf { at - it.lastAt < IDLE_SPLIT_MS }?.addReading(StoppedRecord(at, reading.reason), reading)
            }
        }
        changes.update { it + 1 }
        return shown
    }

    /** Marks [at] in [session]'s log ([ModemSession.mark]); false if not written. */
    fun mark(session: ModemSession, at: Long): Boolean = session.mark(at).also { if (it) changes.update { n -> n + 1 } }

    /** Takes back [session]'s mark at [at] ([ModemSession.unmark]). */
    fun unmark(session: ModemSession, at: Long): Boolean = session.unmark(at).also { if (it) changes.update { n -> n + 1 } }

    /** Saves the live log as [name] in [folder] (null: none); recording goes on into it. */
    fun saveSession(session: ModemSession, name: String, folder: String? = null) {
        sampleRaws(session, all = true)
        synchronized(sessionLock) { session.file = logs.saveLive(session.file, name, folder) }
        changes.update { it + 1 }
    }

    /** Saves each new log into [folder] (null: none); a current log elsewhere ends so the next starts there. */
    fun recordInto(folder: String?) {
        logs.recordFolder = folder
        if (folder == null) return
        val session = synchronized(sessionLock) { live.value } ?: return
        if (logs.folderOf(session.file).equals(folder, ignoreCase = true)) return
        startNewLog(session)
    }

    /** Renames a log folder ([LogStore.renameFolder]); the log being written follows if it is in there. */
    fun renameLogFolder(old: String, new: String) {
        synchronized(sessionLock) {
            val session = live.value
            logs.renameFolder(old, new, session?.file)?.let { session?.file = it }
        }
        changes.update { it + 1 }
    }

    /** Removes a log folder but keeps its logs; copying them out happens outside the session lock. */
    fun dropLogFolder(name: String) {
        logs.dropFolderDocuments(name)
        synchronized(sessionLock) {
            val session = live.value
            logs.dropFolderFiles(name, session?.file)?.let { session?.file = it }
        }
        changes.update { it + 1 }
    }

    /**
     * Ends [session] if it is still being written (else returns null); the next reading starts a new, unsaved log. The
     * returned job samples, closes and moves out the ended one.
     */
    fun startNewLog(session: ModemSession): Job? {
        val at = System.currentTimeMillis()
        synchronized(sessionLock) {
            if (live.value !== session) return null
            live.value = null
        }
        session.addApp(at, -1, "The log ends here: a new log was started")
        // Into the next log, which starts with the next reading.
        ModemJournal.add("A new log was started after «${session.file.nameWithoutExtension}»")
        changes.update { it + 1 }
        return scope.launch(Dispatchers.IO) {
            sampleRaws(session, all = true)
            closeLog(session)
            runCatching { logs.prune() }
        }
    }

    /**
     * Ends [session] like [startNewLog] and deletes its log, saved or not (else returns null when it is no longer being
     * written). The returned job closes and deletes it.
     */
    fun discardLog(session: ModemSession): Job? {
        synchronized(sessionLock) {
            if (live.value !== session) return null
            live.value = null
        }
        ModemJournal.add("A new log was started; the one before it was discarded")
        changes.update { it + 1 }
        return scope.launch(Dispatchers.IO) {
            runCatching { session.close() }
            // Deleted while still counted as written, so a prune never packs or moves it first.
            synchronized(sessionLock) { logs.discard(session.file) }
            runCatching { logs.prune() }
        }
    }

    /**
     * Adds a raw diagnostics sample to [session]'s log ([com.efira.app.modem.log.RawsRecord]; Qualcomm with root): once
     * a minute, and with [all] on save or end ([halt], [stopping]). Only while that helper is reading anyway: asking
     * would start it.
     */
    private fun sampleRaws(session: ModemSession, all: Boolean = false, stopping: Boolean = false) {
        runCatching {
            val at = System.currentTimeMillis()
            if ((halted.value && !stopping) || !session.sampled || at - session.lastAt > SAMPLE_WHILE_READ_MS) return
            val sample = qcOrNull?.diagRaws()?.let(com.efira.app.modem.log.RawSample::parse) ?: return
            session.addRaws(at, sample, all)
        }
    }

    /** Why root reading failed last time (readings then come from Android); null while it works. */
    val rootProblem = MutableStateFlow<RootFailure?>(null)

    /** Root permission: asked once at launch (the root manager's prompt), then kept. */
    val rootAccess: StateFlow<com.efira.app.modem.qc.RootAccess> get() = com.efira.app.modem.qc.RootShell.access

    /** Bumped by [recheckRoot] to restart the readings and the way in to the modem. */
    private val rootTries = MutableStateFlow(0)

    /**
     * Bumped each time the modem is up after a restart by the app: a helper lost to it is started again at once, not after
     * [ROOT_RETRY_MS] ([untilPast]).
     */
    private val modemStarts = MutableStateFlow(0)

    /** The modem was told to restart, and nothing will say when it is up: counted as up after [MODEM_DOWN_MS]. */
    private fun modemRestarting() {
        scope.launch {
            kotlinx.coroutines.delay(MODEM_DOWN_MS)
            modemStarts.update { it + 1 }
        }
    }

    /** Helpers never reached the modem: Android's readings until [recheckRoot]. */
    @Volatile
    private var noModem: RootFailure? = null

    /** Asks for root anew (a refusal is not kept) and looks for the modem again. */
    fun recheckRoot() {
        com.efira.app.modem.qc.RootShell.forget()
        noModem = null
        rootSwitchedOff()
        held.value = emptyMap()
        rootTries.update { it + 1 }
    }
    val permitted: Boolean get() = android.permitted

    /**
     * The modem family the root path reads ([familyNow]), for pages that offer a family's own settings and actions:
     * taken again at each root reading pass and when UNISOC is ruled out.
     */
    val family: StateFlow<SourceKind> get() = familyState
    private val familyState by lazy {
        MutableStateFlow(familyNow()).also { known ->
            scope.launch(Dispatchers.Default) { com.efira.app.modem.unisoc.UnisocSource.ruledOut.collect { known.value = familyNow() } }
        }
    }

    val state: StateFlow<ModemState> =
        combine(readings(), places().onEach(::recordPlace).distinctUntilChanged(::samePlace), cellFiles?.index ?: kotlinx.coroutines.flow.flowOf(FileCellIndex.EMPTY)) { reading, place, files ->
            collect(reading)
            name(reading, place, files).also(::tellPlace)
        }
            .flowOn(Dispatchers.Default)
            // No replay after the last collector leaves: a new one starts from waiting, not a stale cell.
            .stateIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 3_000, replayExpirationMillis = 0), ModemState())

    /** A debug build plays a readings script from its files instead: the emulator has no real network. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun readings(): Flow<Reading> = combine(
        rootTries,
        halted,
        settings.remoteDevices.state,
        settings.activeRemoteDeviceId.state,
    ) { _, stop, devices, activeId ->
        Pair(stop, activeId?.let { id -> devices.firstOrNull { it.id == id } })
    }.flatMapLatest { (stop, remoteDevice) ->
        flow {
            // Switching between local and remote devices clears cached forcing state and loads that device's CA combos.
            held.value = emptyMap()
            caught.value = runCatching { activeComboCatcher().known() }.getOrDefault(emptyMap())
            // Halted: nothing is read and no helper started until [resume].
            if (stop) return@flow
            if (remoteDevice != null) {
                when (remoteDevice.type) {
                    com.efira.app.remotemodem.RemoteDeviceType.QUALCOMM -> {
                        familyState.value = SourceKind.QUALCOMM
                        emitAll(remoteQualcomm.readings(remoteDevice.host, remoteDevice.port) { settings.modemRate.value.ms })
                    }
                    com.efira.app.remotemodem.RemoteDeviceType.MEDIATEK -> {
                        familyState.value = SourceKind.MEDIATEK
                        emitAll(remoteMediatek.readings(remoteDevice.endpoint) { settings.modemRate.value.ms })
                    }
                }
                return@flow
            }
            val script = if (BuildConfig.DEBUG) File(context.filesDir, ScriptSource.FILE).takeIf { it.isFile } else null
            when {
                script != null -> emitAll(ScriptSource(script).readings())
                else -> {
                    var reached = false
                    // The modem's starts ([modemStarts]) this pass began after, or read the modem through.
                    var starts: Int
                    // Root is given up for this run only when it cannot work; a lost or busy helper is retried.
                    while (true) {
                        starts = modemStarts.value
                        // The family this pass reads, for telling a UNISOC rule-out from any other failure.
                        val tried = familyNow().also { familyState.value = it }
                        val next = try {
                            // No retry before [recheckRoot]: each new collection would wait for the helper.
                            noModem?.let { throw it }
                            // Debug builds read a rooted phone without root after
                            // `adb shell setprop debug.efira.noroot 1` and [recheckRoot].
                            if (com.efira.app.modem.qc.RootShell.leftOut()) throw RootFailure(RootFailure.Reason.NO_ROOT, "root left out for testing (debug.efira.noroot)")
                            // A timed retry keeps the problem set until it works; any other start clears it.
                            val off = rootProblem.value?.takeIf { it.reason.passing }
                            if (off == null) {
                                // A phone without root is no news at each start.
                                rootProblem.value?.takeIf { it.reason != RootFailure.Reason.NO_ROOT }?.let { ModemJournal.add("Root reading tried again (it was off: ${it.message})") }
                                rootProblem.value = null
                            }
                            // MediaTek's path is untested.
                            val rate = { settings.modemRate.value.ms }
                            val source = when (tried) {
                                SourceKind.SHANNON -> shannon.readings(rate)
                                SourceKind.MEDIATEK -> mediatek.readings(rate)
                                SourceKind.UNISOC -> unisoc.readings(rate)
                                else -> qualcomm.readings(rate)
                            }
                            emitAll(
                                // A helper that breaks off counts as lost (below), not an app crash. Upstream only:
                                // collector errors aren't the helper's.
                                source.catch { throw com.efira.app.modem.qc.asRootFailure(it) }.onEach {
                                    reached = true
                                    starts = modemStarts.value
                                    if (rootProblem.value != null) {
                                        off?.let { ModemJournal.add("Root reading back (it was off: ${it.message})") }
                                        rootProblem.value = null
                                    }
                                }
                                    // The listeners [noteNetworks] set.
                                    .onCompletion { android.extras.stop() },
                            )
                            AfterRootFailure.GIVE_UP
                        } catch (caught: RootFailure) {
                            // A helper gone after the modem was read is LOST, not NO_HELPER; one that is there and
                            // found no log (heldOnly) is not gone.
                            val failure = if (caught.reason == RootFailure.Reason.NO_HELPER && reached && !mediatek.heldOnly) RootFailure(RootFailure.Reason.LOST, caught.message.orEmpty()) else caught
                            val step = afterRootFailure(tried, com.efira.app.modem.unisoc.UnisocSource.ruledOut.value, failure.reason)
                            if (step != AfterRootFailure.OTHER_FAMILY) {
                                if (failure.reason == RootFailure.Reason.NO_HELPER) noModem = failure
                                // Journaled once while unchanged: retries every 30 s would flood the log.
                                if (rootProblem.value?.message != failure.message) {
                                    ModemJournal.add("Root reading off: ${failure.message}; Android's readings instead" + if (step == AfterRootFailure.RETRY) ", root again every ${ROOT_RETRY_MS / 1000} s" else "")
                                }
                                rootProblem.value = failure
                            }
                            step
                        }
                        if (next == AfterRootFailure.OTHER_FAMILY) continue
                        // Fallback: Android's readings, plus Shizuku's extras when available.
                        if (next == AfterRootFailure.GIVE_UP) {
                            if (rootProblem.value != null) emitAll(withoutRoot())
                            break
                        }
                        withTimeoutOrNull(ROOT_RETRY_MS) { emitAll(withoutRoot().untilPast(modemStarts, starts)) }
                        if (modemStarts.value != starts) ModemJournal.add("Root reading tried again at once: the modem has restarted")
                    }
                }
            }
        }
    }.map(::record)
        .onStart { scope.launch(Dispatchers.Default) { undoSearches() } }
        // Collection stopped: flush the log.
        .onCompletion { live.value?.let { session -> scope.launch(Dispatchers.IO) { session.flush() } } }

    /** Android's readings with what the shell user adds: telephony's own, or the modem's log on MediaTek or Samsung. */
    private fun withoutRoot(): Flow<Reading> {
        if (samsungLogHere || (!mediatekLogHere && !motoLogHere)) {
            val base = shell.readings(android.readings(cellPush) { if (shell.unisocLogSays) com.efira.app.modem.unisoc.UnisocSource.BESIDE_LOG_MS else cellPush.interval ?: ANDROID_MS })
            if (!samsungLogHere) return base
            return samsungLog.overShell(base, allowed = com.efira.app.modem.shizuku.ShizukuAccess::allowed, wanted = { settings.modemSamsungLog.value }).map(shell::withCall)
        }
        val moto = if (motoLogHere) motoLog else null
        val base = android.readings(if (moto != null) cellPush else null) {
            when {
                mediatekLog.readsLog -> settings.modemRate.value.ms
                moto != null -> cellPush.interval ?: ANDROID_MS
                else -> ANDROID_MS
            }
        }
        val readings = mediatekLog.overShell(
            base, rateMs = { settings.modemRate.value.ms }, allowed = com.efira.app.modem.shizuku.ShizukuAccess::allowed,
            wanted = { settings.modemMtkLog.value },
        )
        if (moto == null) return shell.readings(readings)
        return shell.readings(readings)
            .onEach { moto.turn(settings.modemMtkLog.value && com.efira.app.modem.shizuku.ShizukuAccess.allowed()) }
            .onCompletion { moto.leave() }
    }

    /** What each SIM is forced to (by slot) as last read; absent until read. */
    val forcing: StateFlow<Map<Int, Forcing>> get() = held
    private val held = MutableStateFlow<Map<Int, Forcing>>(emptyMap())
    private val nrModes = com.efira.app.modem.qc.NrModeMemory(context)
    private val usages = com.efira.app.modem.qc.UsageMemory(context)
    private val allowTwoG = AllowTwoG(context)
    private val androidTypes = AndroidTypes(context)

    /** Technologies written past Android to a Qualcomm modem, by slot; [typesPutBack] spots Android undoing them. */
    private val typesPastAndroid = java.util.concurrent.ConcurrentHashMap<Int, Set<Rat>>()
    private val typesPutBackSaid: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** PLMN locks the app set; the Qualcomm reading restores one the modem forgets. */
    private val plmnLocks = com.efira.app.modem.qc.PlmnLockMemory(context)

    /**
     * The modem restart that [force] with hold left for the end of a series (Shannon's locks). True when the modem was
     * restarted.
     */
    suspend fun settleForcing(slot: Int): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val restarted = try {
            shannonForcing.settle(slot)
        } catch (failure: java.io.IOException) {
            ModemJournal.add("Forcing: the modem was not restarted for its locks — ${failure.message}", slot)
            false
        }
        if (restarted) held.update { all -> all[slot]?.let { all + (slot to it.copy(lockPending = false)) } ?: all }
        restarted
    }

    /**
     * Reads what a SIM is forced to, after applying [command] if given; changes survive a reboot. [hold]: more follow, and
     * [settleForcing] after them.
     */
    suspend fun force(slot: Int, command: ForcingCommand? = null, hold: Boolean = false): ForcingResult {
        // Locks that hold only on their technology: a Qualcomm modem's own items, and channels in Android's radio interface.
        val typesAround = (command is ForcingCommand.LockCellOf || command is ForcingCommand.ReleaseCellOf) && kotlinx.coroutines.withContext(Dispatchers.IO) {
            if (forcingViaShizuku || rootShellForcing(menulessNow(), false) { familyNow() }) (held.value[slot] ?: carry(slot, null).state)?.older?.narrows == true
            else familyNow() == SourceKind.QUALCOMM
        }
        if (!typesAround) {
            // A choice of the user's own is not undone by a later release, nor by the end of a search.
            if (command is ForcingCommand.Technologies || command is ForcingCommand.ClearAll) com.efira.app.modem.qc.OlderTypeMemory(context, slot).run {
                set(null)
                searching = null
            }
            // A read: a search the app's end cut off is undone first.
            if (command == null) undoSearch(slot)?.takeIf { it.state != null }?.let { return it }
            return carry(slot, command, hold)
        }
        val steps = olderSteps(slot)
        return if (command is ForcingCommand.LockCellOf) steps.lock(command, held.value[slot]) else steps.release(command as ForcingCommand.ReleaseCellOf)
    }

    private fun olderSteps(slot: Int) =
        com.efira.app.modem.qc.OlderLockSteps(com.efira.app.modem.qc.OlderTypeMemory(context, slot), settle = { simBack(slot) }) { carry(slot, it) }

    /** Searches for channels of another technology, by slot; one that is over stays until [endSearch] forgets it. */
    val olderSearches: StateFlow<Map<Int, OlderSearch>> get() = searches
    private val searches = MutableStateFlow<Map<Int, OlderSearch>>(emptyMap())

    /** What ends the search of a slot early: the lock to end it with, or null for none. */
    private val searchCuts = java.util.concurrent.ConcurrentHashMap<Int, kotlinx.coroutines.CompletableDeferred<ForcingCommand.LockCellOf?>>()

    /** Slots whose search nobody watches any more: it is dropped as it ends. */
    private val searchForgotten: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Holds the SIM to [rat] for the time it takes to hear the channels there ([SEARCH_ARRIVE_MS], then at most
     * [SEARCH_LISTEN_MS]), and locks what [pick] returns for them; null gives the SIM its technologies back. Only where
     * the app holds the SIM to a locked technology ([OlderLockRules.narrows]). Runs to its end even if the caller is
     * gone; [endSearch] shortens it.
     */
    suspend fun searchOlder(slot: Int, rat: Rat, pick: (List<HeardChannel>) -> ForcingCommand.LockCellOf? = { null }): ForcingResult {
        val cut = kotlinx.coroutines.CompletableDeferred<ForcingCommand.LockCellOf?>()
        if (searchCuts.putIfAbsent(slot, cut) != null) return ForcingResult(held.value[slot], null)
        searchForgotten.remove(slot)
        searches.update { it + (slot to OlderSearch(rat, OlderSearch.Stage.MOVING)) }
        fun stage(stage: OlderSearch.Stage) = searches.update { all -> all[slot]?.let { all + (slot to it.copy(stage = stage)) } ?: all }
        return scope.async(Dispatchers.Default) {
            val began = SystemClock.elapsedRealtime()
            try {
                olderSteps(slot).search(rat, held.value[slot]) {
                    stage(OlderSearch.Stage.LISTENING)
                    listen(slot, rat, cut)
                    val heard = searches.value[slot]?.heard.orEmpty()
                    val lock = if (cut.isCompleted) cut.await() else pick(heard)
                    val took = (SystemClock.elapsedRealtime() - began) / 1000
                    ModemJournal.add("${rat.label} search: ${heard.joinToString(", ") { it.first.toString() }.ifEmpty { "nothing" }} heard in $took s", slot)
                    stage(if (lock != null) OlderSearch.Stage.LOCKING else OlderSearch.Stage.RETURNING)
                    lock
                }
            } finally {
                searchCuts.remove(slot, cut)
                if (searchForgotten.remove(slot)) searches.update { it - slot } else stage(OlderSearch.Stage.OVER)
            }
        }.await()
    }

    /** Collects what the SIM hears into [searches] until the time is up or [cut] ends it. */
    private suspend fun listen(slot: Int, rat: Rat, cut: kotlinx.coroutines.CompletableDeferred<ForcingCommand.LockCellOf?>) = kotlinx.coroutines.coroutineScope {
        val arrived = kotlinx.coroutines.CompletableDeferred<Unit>()
        // Collecting also keeps the modem being read when no page does.
        val reading = launch {
            state.collect { now ->
                val heard = channelsHeard(now.sims.firstOrNull { it.sim.slot == slot }, rat)
                if (heard.isEmpty()) return@collect
                searches.update { all -> all[slot]?.let { all + (slot to it.with(heard)) } ?: all }
                arrived.complete(Unit)
            }
        }
        withTimeoutOrNull(SEARCH_ARRIVE_MS) { select { cut.onAwait { }; arrived.onAwait { } } }
        // The modem names the neighbours a few at a time: over once no new one comes.
        val from = SystemClock.elapsedRealtime()
        var newAt = from
        var channels = 0
        while (arrived.isCompleted && !cut.isCompleted) {
            val now = SystemClock.elapsedRealtime()
            val heard = searches.value[slot]?.heard?.size ?: 0
            if (heard != channels) newAt = now
            channels = heard
            if (now - newAt >= SEARCH_QUIET_MS || now - from >= SEARCH_LISTEN_MS) break
            withTimeoutOrNull(SEARCH_STEP_MS) { cut.await() }
        }
        reading.cancel()
    }

    /** Ends the search of [slot] now, with [lock] or none; [forget]: nothing shows it any more. */
    fun endSearch(slot: Int, lock: ForcingCommand.LockCellOf? = null, forget: Boolean = false) {
        val cut = searchCuts[slot]
        if (forget) {
            searchForgotten.add(slot)
            // Over already, or just now.
            if (!searchCuts.containsKey(slot)) searches.update { it - slot }
        }
        cut?.complete(lock)
    }

    /** Gives a SIM back what a search cut off by the app's end took ([com.efira.app.modem.qc.OlderLockSteps.undoSearch]). */
    private suspend fun undoSearch(slot: Int): ForcingResult? {
        if (searchCuts.containsKey(slot) || com.efira.app.modem.qc.OlderTypeMemory(context, slot).searching == null) return null
        val back = olderSteps(slot).undoSearch() ?: return null
        ModemJournal.add("A search ended with the app; the SIM's technologies are given back" + (back.error?.let { " — $it" } ?: ""), slot)
        return back
    }

    /** [undoSearch] for each SIM once the app is up; the way in to the modem may take a while to answer. */
    private suspend fun undoSearches() {
        for (slot in 0..1) for (attempt in 0 until SEARCH_UNDO_TRIES) {
            val back = undoSearch(slot) ?: break
            if (back.error == null && back.state != null) break
            kotlinx.coroutines.delay(SEARCH_UNDO_GAP_MS)
        }
    }

    /**
     * Waits after a modem restart until Android has the SIM again, and a little more for the network types its system may
     * set then: chosen earlier, technologies would go past Android and be replaced.
     */
    private suspend fun simBack(slot: Int) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val until = System.currentTimeMillis() + SIM_BACK_MS
        while (!androidTypes.present(slot) && System.currentTimeMillis() < until) kotlinx.coroutines.delay(500)
        kotlinx.coroutines.delay(SIM_TYPES_MS)
    }

    /** [force] for one command. */
    private suspend fun carry(slot: Int, command: ForcingCommand?, hold: Boolean = false): ForcingResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        asked(slot, command)
        if (forcingViaShizuku || (!remoteQualcommActive && rootShellForcing(menulessNow(), false) { activeFamily() })) return@withContext forceWithoutRoot(slot, command)
        try {
            val family = activeFamily()
            // Locks set without root: Android gives them to the modem again each time its radio comes on, whatever root
            // released since. Shannon's own forcing sees to it.
            if (command is ForcingCommand.ClearAll && !remoteQualcommActive) {
                if (family != SourceKind.SHANNON && shellByRoot.recorded(slot)) shellByRoot.wholeChannel(slot, null)
                shellByRoot.giveBackTypes(slot)
            }
            val (state, failure) = if (family == SourceKind.SHANNON) {
                val answer = shannonForcing.control(slot, command, hold)
                // No menu here: Android's radio interface from now on. Never on a Pixel, whatever its helper says.
                if (answer.first == null && com.efira.app.modem.sec.saysNoMenu(answer.second) && !com.efira.app.modem.sec.ShannonNv.pixel) {
                    val port = menuOverPort()
                    if (port) portMenuUnknown = true
                    ModemJournal.add("Forcing: ${if (port) "the menu on the modem's diagnostic port is not one the app knows" else "this phone's modem has no engineering menu"} — through Android's radio interface, as the shell user root lends", slot)
                    menuless.value = true
                    return@withContext forceWithoutRoot(slot, command)
                }
                answer
            } else if (family == SourceKind.MEDIATEK) {
                // MediaTek: through the AT channel (untested).
                mediatek.control(slot, command)
            } else {
                // Whole-channel LTE lock (no PCI): SIM 1's via DIAG, SIM 2's only in its NV item copy, read at modem
                // start. Cell and channel locks replace each other.
                val channels = slot <= 1
                // Not read: the lock last shown still counts, or its release would be left out unsaid.
                val heldChannels = if (channels) lteChannels(slot) ?: held.value[slot]?.lteCells.orEmpty().filter { it.pci < 0 }.map { it.earfcn } else emptyList()
                val toChannel = channels && command is ForcingCommand.LockCells && command.pcis.isEmpty()
                val dropChannel = channels && heldChannels.isNotEmpty() &&
                    (command is ForcingCommand.LockCells && command.pcis.isNotEmpty() || command == ForcingCommand.ReleaseCells || command is ForcingCommand.ClearAll)
                val qmiCells = held.value[slot]?.lteCells.orEmpty().any { it.pci >= 0 }
                // NR carriers (an NR lock needs band and spacing) and RRC's frequencies with SSB spacing (FR2: 120 or
                // 240 kHz).
                val carriers = state.value.sims.firstOrNull { it.sim.slot == slot }?.sim?.diag?.nr.orEmpty()
                val told = (command as? ForcingCommand.LockNrCell)?.let { synchronized(sessionLock) { live.value }?.framesNow()?.get(slot)?.ssbCarriers }.orEmpty()
                // Before the technologies: a GSM lock is let go without a modem restart only while the SIM is on GSM.
                val olderError = qualcommOlder(slot, command)
                // Technologies go through Android first, since the phone keeps reapplying its choice ([AndroidTypes]);
                // the modem gets the rest.
                val types = when (command) {
                    is ForcingCommand.Technologies -> command.technologies
                    is ForcingCommand.ClearAll -> command.state.openTechnologies.takeIf { command.state.technologiesForced && command.state.available.isNotEmpty() }
                    else -> null
                }
                val page = (command as? ForcingCommand.ClearAll)?.state ?: held.value[slot]
                val ask = when {
                    command is ForcingCommand.ClearAll -> AndroidTypes.Ask.OWN
                    page != null && types?.containsAll(page.openTechnologies) == true -> AndroidTypes.Ask.ALL
                    else -> AndroidTypes.Ask.THESE
                }
                val byAndroid = !remoteQualcommActive && types != null && typesByAndroid(slot, types, ask, page?.available.orEmpty())
                val left = when {
                    !byAndroid -> command
                    // ClearAll: the rest of it, from a state whose technologies are already open.
                    command is ForcingCommand.ClearAll -> command.copy(state = command.state.copy(technologies = command.state.openTechnologies))
                    else -> null
                }
                // SIM 2's channel lock: write the item and restart the modem before sending the rest (e.g. a QMI cell
                // lock), not after it. No restart for a lock already held.
                val sim2Channel = if (slot == 0 || !(toChannel || dropChannel)) null else {
                    val wanted = if (toChannel) listOf((command as ForcingCommand.LockCells).earfcn) else emptyList()
                    if (wanted == heldChannels) null else lteChannelOnRestart(slot, wanted)
                }
                val change: ((com.efira.app.modem.qc.QmiHeld) -> List<com.efira.app.modem.qc.QmiRequest>)? = when {
                    toChannel -> if (qmiCells) { now -> com.efira.app.modem.qc.QmiForcing.requests(ForcingCommand.ReleaseCells, now) } else null
                    left != null -> { now -> com.efira.app.modem.qc.QmiForcing.requests(left, now, carriers, told) }
                    else -> null
                }
                val (answer, refused) = qc.control(slot, change)
                // Watch a choice written past Android; any other technology change or ClearAll ends the watch.
                if (types != null || command is ForcingCommand.ClearAll) {
                    typesPutBackSaid.remove(slot)
                    if (!remoteQualcommActive && command is ForcingCommand.Technologies && !byAndroid && refused == null) typesPastAndroid[slot] = command.technologies else typesPastAndroid.remove(slot)
                }
                val channelError = when {
                    slot != 0 -> sim2Channel
                    // A refused cell change keeps the channel lock it was to replace; Clear all releases it whatever
                    // else was refused.
                    refused != null && command !is ForcingCommand.ClearAll -> null
                    toChannel -> qc.lteChannelLock(listOf((command as ForcingCommand.LockCells).earfcn))
                    dropChannel -> qc.lteChannelLock(emptyList())
                    else -> null
                }
                val read = if (channels) lteChannels(slot) else emptyList()
                val now = read ?: heldChannels
                val unread = "the channel lock could not be read back".takeIf { read == null && (toChannel || dropChannel) && channelError == null }
                // NSA counts as forced only when the app set it: a phone may hold a SIM to NSA by itself.
                nrModes.reported(slot, answer.selection?.nrMode)
                val state = answer.forcing(nrModes.get(slot))?.let { read ->
                    if (!channels) read else read.copy(
                        lteCells = read.lteCells.orEmpty().filter { it.pci >= 0 } + now.map { CellLock(it, -1) },
                        pciOptional = true,
                        channelRestart = slot != 0,
                        lockPending = read.lockPending || slot in channelPending,
                    )
                }?.let { read ->
                    // Without the modem's files its GSM and 3G locks are not known, so none is offered.
                    val older = runCatching { qc.olderHeld(slot) }.getOrNull()
                    (if (older == null) read else com.efira.app.modem.qc.OlderLocks.shown(read, older).copy(lockPending = read.lockPending || slot in channelPending))
                        .copy(gsmBlocked = qc.gsmBlocked(slot).takeIf { Rat.GSM in read.available }, lteBlocked = qc.lteBlocked(slot))
                }?.let { read -> if (typesPutBack(slot, read)) read.copy(technologiesNote = context.getString(com.efira.app.R.string.modem_forcing_types_put_back)) else read }
                state to listOfNotNull(refused, channelError, unread, olderError).joinToString("; ").ifEmpty { null }
            }
            val shown = state?.let { ownDoing(slot, it, rooted = true) }
            if (shown != null) held.update { it + (slot to shown) }
            if (command != null) live.value?.addNote(System.currentTimeMillis(), slot, command.describe() + (failure?.let { " — $it" } ?: ""))
            // Journal refused changes for debug archives.
            if (command != null && failure != null) ModemJournal.add("Forcing: ${command.describe()} — $failure", slot)
            // A failed read fails Forcing's requirement check; journal why.
            if (command == null && state == null) ModemJournal.add("Forcing read failed: ${failure ?: "no state"}", slot)
            ForcingResult(shown, failure)
        } catch (failure: Exception) {
            val said = failure.message ?: failure.javaClass.simpleName
            // No engineering menu: journal the helper's own message (which service it looked for).
            val logged = (failure as? com.efira.app.modem.sec.NoMenu)?.detail ?: said
            if (failure !is kotlinx.coroutines.CancellationException) ModemJournal.add("Forcing ${if (command == null) "read" else "change"} failed: $logged", slot)
            ForcingResult(null, said)
        }
    }

    /**
     * A Qualcomm SIM's whole-channel LTE lock; null when the modem's file can't be read. Tried again, as it may fail once,
     * but not where the modem answers no file request at all.
     */
    private suspend fun lteChannels(slot: Int): List<Int>? {
        for (attempt in 1..CHANNEL_READS) {
            runCatching { qc.lteChannels(slot) }.onSuccess { return it }
            if (qcOrNull?.filesAway == true) return null
            if (attempt < CHANNEL_READS) kotlinx.coroutines.delay(CHANNEL_READ_MS)
        }
        return null
    }

    /**
     * Sets a Qualcomm SIM's technologies through Android ([AndroidTypes]) first. True when the modem then holds
     * [wanted]; false when Android refuses or the modem doesn't follow (its radio, Android's 2G setting or carrier
     * settings), so the modem must be told. [has]: the modem's technologies (empty: unknown).
     */
    private fun typesByAndroid(slot: Int, wanted: Set<Rat>, ask: AndroidTypes.Ask, has: Set<Rat>): Boolean {
        val available = has.ifEmpty { Rat.entries.toSet() }
        val said = "Network type " + wanted.sortedBy { it.ordinal }.joinToString(" + ") { it.label }
        fun mask(mask: Long) = com.efira.app.modem.shizuku.NetworkTypes.text(mask)
        return when (val outcome = androidTypes.set(slot, wanted, ask)) {
            is AndroidTypes.Outcome.Not -> {
                ModemJournal.add("$said: not through Android (${outcome.why}), the modem is told itself", slot)
                false
            }
            is AndroidTypes.Outcome.Held -> {
                // Telephony has told the modem by the time the call returns; a slow modem gets more reads, an unchanged
                // choice just one. Stop once the modem is on Android's mask: after ClearAll the phone's choice may be
                // narrower than asked.
                val given = com.efira.app.modem.shizuku.NetworkTypes.rats(outcome.mask) intersect available
                var follows = false
                for (read in 0 until if (outcome.told) FOLLOW_READS else 1) {
                    if (read > 0) Thread.sleep(FOLLOW_GAP_MS)
                    val now = runCatching { qualcomm.control(slot).first.selection?.technologies?.intersect(available) }.getOrNull()
                    follows = now == wanted.intersect(available)
                    if (follows || now == given) break
                }
                val android = if (outcome.told) "through Android (${mask(outcome.mask)}; it was ${mask(outcome.was)})" else "Android's choice already (${mask(outcome.mask)})"
                ModemJournal.add("$said: $android" + if (follows) "" else ", the modem does not hold it and is told itself", slot)
                follows
            }
        }
    }

    /** True when [state] lost the technologies written past Android ([typesPastAndroid]); journaled once per write. */
    private fun typesPutBack(slot: Int, state: Forcing): Boolean {
        val written = typesPastAndroid[slot] ?: return false
        val held = state.technologies intersect state.available
        if (held == written intersect state.available) {
            typesPutBackSaid.remove(slot)
            return false
        }
        if (typesPutBackSaid.add(slot)) {
            fun names(rats: Set<Rat>) = rats.sortedBy { it.ordinal }.joinToString(" + ") { it.label }
            ModemJournal.add("Network type ${names(written)}, written to the modem itself, is ${names(held)} again: the phone's system put its own back", slot)
        }
        return true
    }

    /**
     * [force] through Shizuku, or with root lending the shell user ([rootShellForcing]). A change is kept in [held] and
     * noted even if the caller is cancelled before the radio answers ([changeKept]); a plain read is dropped with it.
     */
    private suspend fun forceWithoutRoot(slot: Int, command: ForcingCommand?): ForcingResult {
        val began = System.currentTimeMillis()
        val forcing = shellForcing
        var shown: Forcing? = null
        fun hold(outcome: com.efira.app.modem.shizuku.ShizukuForcing.Outcome) {
            shown = outcome.state?.let { ownDoing(slot, it) }
            shown?.let { state -> held.update { it + (slot to state) } }
        }
        if (command == null) {
            val outcome = forcing.control(slot, null)
            hold(outcome)
            if (outcome.state == null) ModemJournal.add("Forcing read through $shellName failed: ${outcome.error ?: "no state"}", slot)
            return ForcingResult(shown, outcome.error, outcome.note)
        }
        val outcome = changeKept({ forcing.control(slot, command) }) { outcome ->
            val answered = System.currentTimeMillis()
            hold(outcome)
            val said = outcome.error ?: outcome.note
            live.value?.addNote(System.currentTimeMillis(), slot, command.describe() + " ($shellName)" + (said?.let { " — $it" } ?: ""))
            // Untested on phones: journal each change's time and the radio interface's share of it.
            if (forcing === shellByRoot) {
                fun seconds(ms: Long) = "${ms / 100 / 10.0} s"
                ModemJournal.add("Forcing: ${command.describe()} — ${said ?: "done"} (${seconds(System.currentTimeMillis() - began)}, ${seconds(answered - began)} of it through Android's radio interface)", slot)
            }
        }
        return ForcingResult(shown, outcome.error, outcome.note)
    }

    private val shellName: String get() = if (shellForcing === shellByRoot) "Android, as root" else "Shizuku"

    /** Remembers the app's NR mode, technologies and usage for [ownDoing], and PLMN locks to restore. */
    private fun asked(slot: Int, command: ForcingCommand?) {
        when (command) {
            is ForcingCommand.Mode -> nrModes.asked(slot, command.mode)
            is ForcingCommand.Technologies -> nrModes.askedTechnologies(slot, command.technologies, command.byPhone)
            is ForcingCommand.Choice -> {
                nrModes.askedTechnologies(slot, command.technologies)
                command.mode?.let { nrModes.asked(slot, it) }
                command.network?.let { plmnLocks.set(slot, PlmnLock(true, it.mcc, it.mnc, it.mncDigits)) }
            }
            is ForcingCommand.LockPlmn -> plmnLocks.set(slot, PlmnLock(true, command.mcc, command.mnc, command.mncDigits))
            ForcingCommand.ReleasePlmn -> plmnLocks.set(slot, null)
            is ForcingCommand.Usage -> usages.asked(slot, command.usage, held.value[slot]?.usage)
            is ForcingCommand.ClearAll -> {
                nrModes.askedTechnologies(slot, command.state.available)
                plmnLocks.set(slot, null)
            }
            else -> Unit
        }
    }

    /**
     * Separates the phone's own restrictions from the app's forcing: a dual-SIM phone may keep NR to the data SIM
     * (MIUI) or hold a SIM to NSA (some firmware keeps SA to the active SIM only). These and the usage count as forced
     * only when the app set them ([nrModes], [usages]); with root ([rooted]), GSM off by Android's 2G setting is the
     * phone's too ([AllowTwoG]).
     */
    private fun ownDoing(slot: Int, state: Forcing, rooted: Boolean = false): Forcing {
        nrModes.reportedTechnologies(slot, state.technologies)
        val gsmMissing = Rat.GSM in state.available && Rat.GSM !in state.technologies
        val androidOff = if (rooted && gsmMissing && allowTwoG.off(slot, state.technologies intersect state.available)) setOf(Rat.GSM) else emptySet()
        val onlyNr = state.available - androidOff - state.technologies == setOf(Rat.NR)
        val data = SimSlots.slot(context, SubscriptionManager.getDefaultDataSubscriptionId())
        val byPhone = onlyNr && data >= 0 && data != slot && !nrModes.nrOffByApp(slot)
        // Paths that know the phone's own NR mode (QMI helper with memory, Shannon's menu) have decided already.
        val mode = state.nrModeForced ?: run {
            nrModes.reported(slot, state.nrMode)
            state.nrMode == NrMode.SA || state.nrMode != NrMode.BOTH && state.nrMode == nrModes.get(slot)
        }
        usages.reported(slot, state.usage)
        return state.copy(technologiesByPhone = byPhone, androidOff = androidOff, nrModeForced = mode, usageBefore = usages.before(slot))
    }

    /** EN-DC on or off without root: Android's own switch, through Shizuku. */
    suspend fun setEnDc(slot: Int, enabled: Boolean): ForcingResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        var shown: Forcing? = null
        val outcome = changeKept({ shellForcing.setEnDc(slot, enabled) }) { outcome ->
            shown = outcome.state?.let { ownDoing(slot, it) }
            shown?.let { state -> held.update { it + (slot to state) } }
            live.value?.addNote(System.currentTimeMillis(), slot, "EN-DC ${if (enabled) "on" else "off"} ($shellName)" + (outcome.error?.let { " — $it" } ?: ""))
        }
        ForcingResult(shown, outcome.error, outcome.note)
    }

    /**
     * PS detach and re-attach with root ([canReattach]); a Qualcomm modem rewrites its combinations ([combos]) at it.
     * Null on success.
     */
    suspend fun reattach(slot: Int): String? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        try {
            val failure = when (activeFamily()) {
                SourceKind.SHANNON -> {
                    com.efira.app.modem.sec.ShannonNv.of(context).reattach(slot, SimSlots.home(context, slot))
                    null
                }
                SourceKind.MEDIATEK -> mediatek.reattach(slot)
                else -> qc.reattach(slot)
            }
            live.value?.addNote(System.currentTimeMillis(), slot, "PS re-attach" + (failure?.let { " — $it" } ?: ""))
            failure
        } catch (failure: Exception) {
            failure.message ?: failure.javaClass.simpleName
        }
    }

    /**
     * Gets the NR combinations where [reattach] gave only LTE ones (a network without NR never asks for them): blocks
     * NR so the SIM detaches and returns, then unblocks. Null on success, else the error.
     */
    suspend fun nrCycle(slot: Int): String? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        try {
            val failure = qc.nrCycle(slot)
            live.value?.addNote(System.currentTimeMillis(), slot, "NR off and on" + (failure?.let { " — $it" } ?: ""))
            failure
        } catch (failure: Exception) {
            failure.message ?: failure.javaClass.simpleName
        }
    }

    /** Whether the SIM has NR at all; null until its bands are read. */
    fun hasNr(slot: Int): Boolean? = held.value[slot]?.takeIf { it.bandsNote == null }?.let { !it.hardware[BandFamily.NR].isNullOrEmpty() }

    private val shannonCombos = com.efira.app.modem.sec.ShannonCombos()

    /** Shannon band combinations from the .binarypb files (root); [lteChoice] picks the LTE file if ambiguous. */
    suspend fun shannonCombos(lteChoice: String? = null): com.efira.app.modem.sec.ShannonCombos.Result =
        kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("Band combinations read") { shannonCombos.read(lteChoice) } }

    /** The Shannon engineering menu driven by hand through the root helper. */
    suspend fun engOpen(part: Int): com.efira.app.modem.sec.EngScreen = kotlinx.coroutines.withContext(Dispatchers.IO) { shannonForcing.engOpen(part) }

    suspend fun engSelect(number: Int): com.efira.app.modem.sec.EngScreen = kotlinx.coroutines.withContext(Dispatchers.IO) { shannonForcing.engSelect(number) }

    suspend fun engBack(): com.efira.app.modem.sec.EngScreen = kotlinx.coroutines.withContext(Dispatchers.IO) { shannonForcing.engBack() }

    suspend fun engText(text: String): com.efira.app.modem.sec.EngScreen = kotlinx.coroutines.withContext(Dispatchers.IO) { shannonForcing.engText(text) }

    suspend fun engScreen(): com.efira.app.modem.sec.EngScreen = kotlinx.coroutines.withContext(Dispatchers.IO) { shannonForcing.engScreen() }

    /** The menu's parts that can be opened now (fewer over the diagnostic port). */
    fun engParts(): List<Int> = shannonForcing.engParts()

    /** True while only menu lines with a key can be picked (over the diagnostic port). */
    fun engKeysOnly(): Boolean = shannonForcing.engKeysOnly()

    fun engClose() {
        scope.launch(Dispatchers.IO) { runCatching { shannonForcing.engClose() } }
    }

    /** Shannon NV (root): names from the firmware, values over the AT channel. */
    private val shannonNv by lazy { com.efira.app.modem.sec.ShannonNv.of(context) }

    private val modemLteCa by lazy { com.efira.app.modem.sec.ModemLteCa.Reader(context, shannonNv) }

    /** LTE CA a Shannon modem keeps in NV, from its carrier configuration (Exynos 5123, 5300); null where none. */
    suspend fun shannonModemLte(slot: Int): com.efira.app.modem.sec.ModemLteCa? =
        kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("LTE combinations read", slot) { modemLteCa.read(slot) } }

    suspend fun nvNames(): List<String> = kotlinx.coroutines.withContext(Dispatchers.IO) { shannonNv.names() }

    /** A Shannon modem's firmware, carrier configurations and temperatures (sec/ShannonInfo). */
    suspend fun shannonInfo(): com.efira.app.modem.sec.ShannonModemInfo = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("Modem info read") { com.efira.app.modem.sec.ShannonInfo.read(context) } }

    suspend fun nvRead(names: List<String>): Map<String, com.efira.app.modem.sec.NvValue?> =
        kotlinx.coroutines.withContext(Dispatchers.IO) { shannonNv.read(names) }

    /** Writes NV elements, keeping old values for [nvRestore]; noted in the log. */
    suspend fun nvWrite(writes: List<com.efira.app.modem.sec.NvWrite>, requireAll: Boolean = false): com.efira.app.modem.sec.NvWriteResult =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            shannonNv.write(writes, requireAll).also { result -> noteNv(writes.map { "${it.name}[${it.index}]=${com.efira.app.modem.sec.ShannonNv.hex(it.value)}" }, result) }
        }

    fun nvChanges(): List<com.efira.app.modem.sec.NvChange> = shannonNv.changes()

    fun nvOriginal(name: String, index: Int): ByteArray? = shannonNv.original(name, index)

    suspend fun nvRestore(list: List<com.efira.app.modem.sec.NvChange>): com.efira.app.modem.sec.NvWriteResult =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            shannonNv.restore(list).also { result -> noteNv(list.map { "${it.name}[${it.index}] back" }, result) }
        }

    /** Shannon combination files changed through the app's root module. */
    private val ueCapModule by lazy { com.efira.app.modem.sec.UeCapModule(context) }

    suspend fun uecapState(): com.efira.app.modem.sec.UeCapModule.State = kotlinx.coroutines.withContext(Dispatchers.IO) { ueCapModule.state() }

    suspend fun uecapOwners(name: String): List<String> = kotlinx.coroutines.withContext(Dispatchers.IO) { ueCapModule.owners(name) }

    /** File to edit: [base], its entries, what can be added ([catalog]; null: nothing), the module's copy ([ours]). */
    class UeCapLoaded(
        val base: ByteArray,
        val entries: List<com.efira.app.modem.sec.UeCapEdit.Entry>,
        val ours: List<com.efira.app.modem.sec.UeCapEdit.Entry>?,
        val catalog: com.efira.app.modem.sec.UeCapBuild.Catalog?,
    )

    suspend fun uecapLoad(name: String, lte: Boolean): UeCapLoaded =
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            val loaded = kotlinx.coroutines.withContext(Dispatchers.IO) { ueCapModule.load(name) }
            UeCapLoaded(
                base = loaded.base,
                entries = com.efira.app.modem.sec.UeCapEdit.entries(loaded.base, lte),
                ours = loaded.ours?.let { com.efira.app.modem.sec.UeCapEdit.entries(it, lte) },
                catalog = runCatching { com.efira.app.modem.sec.UeCapBuild.catalog(loaded.base, lte) }.getOrNull(),
            )
        }

    /** LTE combinations in the phone's other LTE files that [have] lacks, once each. */
    suspend fun uecapLteExtra(except: String, have: Set<com.efira.app.modem.qc.CaCombo>): List<com.efira.app.modem.sec.UeCapEdit.Entry> =
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            val seen = HashSet(have)
            val out = ArrayList<com.efira.app.modem.sec.UeCapEdit.Entry>()
            for (name in kotlinx.coroutines.withContext(Dispatchers.IO) { ueCapModule.lteFiles() } - except) {
                val bytes = runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { ueCapModule.read(name) } }.getOrNull() ?: continue
                for (entry in com.efira.app.modem.sec.UeCapEdit.entries(bytes, lte = true)) if (entry.combo.bands.isNotEmpty() && seen.add(entry.combo)) out += entry
            }
            out
        }

    /** Writes the changed file into the module ([base]: its source; [now]: in place at once too); noted in the log. */
    suspend fun uecapSave(name: String, bytes: ByteArray, base: ByteArray, now: Boolean, what: String) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        ueCapModule.save(name, bytes, base, now)
        live.value?.addNote(System.currentTimeMillis(), 0, "UE capability file $name: $what" + if (now) " (now)" else " (after reboot)")
    }

    suspend fun uecapRemove(name: String) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        ueCapModule.remove(name)
        live.value?.addNote(System.currentTimeMillis(), 0, "UE capability file $name: back to the vendor's")
    }

    /**
     * Combination file preferences of a Pixel's Shannon modem (sec/UeCapPrefs): per file, the rows it can have; whether
     * root modules exist, a change waits for a modem restart, or nothing mounts the module at boot ([unmounted]:
     * KernelSU without a metamodule, changes last until reboot); and [profileState] where `ap_plmn_mapping.binarypb` exists.
     */
    class ShannonPrefs(
        val files: List<ShannonPrefsFile>,
        val modules: Boolean,
        val waiting: Boolean,
        val unmounted: Boolean = false,
        val profileState: ShannonProfileState? = null,
    )

    /**
     * A combination file ([lte]: the LTE CA one): its rows ([available]), those switched off, active per-band NR limits,
     * distinct NR bands, and other root modules installing it ([owners] enabled, [disabled] disabled for the app's).
     */
    class ShannonPrefsFile(
        val name: String,
        val lte: Boolean,
        val available: Set<com.efira.app.modem.sec.UeCapPrefs.Pref>,
        val off: Set<com.efira.app.modem.sec.UeCapPrefs.Pref>,
        val owners: List<String>,
        val disabled: List<String>,
        val bandLimits: List<com.efira.app.modem.sec.UeCapPrefs.BandLimit> = emptyList(),
        val nrBands: List<Int> = emptyList(),
    )

    /** State of `ap_plmn_mapping.binarypb` carrier profile selection on Pixel 9 and later. */
    class ShannonProfileState(
        val activeCarrier: String?,
        val simPlmns: List<String>,
        val profiles: List<com.efira.app.modem.sec.UeCapMapping.Profile>,
        val ownedByUs: Boolean,
        val owners: List<String>,
        val disabled: List<String>,
    )

    /** Files the modem's request named at the last successful read ([shannonPrefs]). */
    @Volatile private var shannonPrefsNames: List<String> = emptyList()

    @SuppressLint("MissingPermission")
    private fun currentSimPlmns(): List<String> {
        val fromSubs = runCatching {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            sm?.activeSubscriptionInfoList.orEmpty().mapNotNull { info ->
                val mcc = info.mccString?.takeIf { it.length == 3 } ?: return@mapNotNull null
                val mnc = info.mncString?.takeIf { it.length in 2..3 } ?: return@mapNotNull null
                "$mcc-$mnc"
            }
        }.getOrDefault(emptyList())
        val fromCells = state.value.sims.mapNotNull { sim ->
            val cell = sim.sim.cells.firstOrNull { !it.mcc.isNullOrBlank() && !it.mnc.isNullOrBlank() } ?: return@mapNotNull null
            "${cell.mcc}-${cell.mnc}"
        }
        return (fromSubs + fromCells).distinct()
    }

    suspend fun shannonPrefs(): ShannonPrefs = kotlinx.coroutines.withContext(Dispatchers.IO) {
        // Right after a change shared_modem_platform may not have written a new request (the old one names gone
        // combinations): then use files with kept preferences, or the last successful read's. The LTE CA file only when
        // the phone names it.
        val names = runCatching { shannonCombos.read().let { listOfNotNull(it.lteFile?.takeIf { _ -> it.lteChoices.isEmpty() }, it.nrFile) } }
            .onSuccess { shannonPrefsNames = it }
            .getOrElse { failure ->
                val asked = (failure as? com.efira.app.modem.sec.ShannonCombos.Failure)?.kind == com.efira.app.modem.sec.ShannonCombos.Failure.Kind.NO_FILE
                ueCapModule.prefsFiles().sortedBy { !com.efira.app.modem.sec.UeCapPrefs.lteFile(it) }
                    .ifEmpty { if (asked) shannonPrefsNames else emptyList() }
                    .ifEmpty { throw failure }
            }
        val state = ueCapModule.state()
        val baseNrName = names.firstOrNull { !com.efira.app.modem.sec.UeCapPrefs.lteFile(it) }
        val variant = baseNrName?.let { com.efira.app.modem.sec.UeCapConfig.variant(it) }
        val profileState = if (variant != null && ueCapModule.hasMappingFile()) {
            val mapFile = com.efira.app.modem.sec.UeCapMapping.FILE_NAME
            val simPlmns = currentSimPlmns()
            val activeCarrier = runCatching {
                com.efira.app.modem.sec.UeCapMapping.resolve(ueCapModule.read(mapFile), simPlmns)
            }.getOrNull() ?: com.efira.app.modem.sec.UeCapConfig.carrierOf(baseNrName)
            ShannonProfileState(
                activeCarrier = activeCarrier,
                simPlmns = simPlmns,
                profiles = runCatching { ueCapModule.profilesForVariant(variant) }.getOrDefault(emptyList()),
                ownedByUs = mapFile in state.files,
                owners = runCatching { ueCapModule.owners(mapFile) }.getOrDefault(emptyList()),
                disabled = state.disabled[mapFile].orEmpty(),
            )
        } else {
            null
        }
        // When ap_plmn_mapping selects a carrier profile that shared_modem_platform serves unfiltered (no new
        // uecap_log_file), edit that carrier's active NR file instead of the stale file from the last log.
        val activeNrName = profileState?.activeCarrier?.let { carrier ->
            profileState.profiles.firstOrNull { it.name == carrier }?.fileName
        }
        val activeNames = if (activeNrName != null && baseNrName != null && activeNrName != baseNrName) {
            names.map { if (it == baseNrName) activeNrName else it }
        } else {
            names
        }
        val files = activeNames.map { name ->
            val lte = com.efira.app.modem.sec.UeCapPrefs.lteFile(name)
            val loaded = ueCapModule.load(name)
            val own = loaded.ours ?: loaded.base
            ShannonPrefsFile(
                name = name,
                lte = lte,
                available = com.efira.app.modem.sec.UeCapPrefs.present(own, lte),
                off = ueCapModule.prefs(name).filter { it.lte == lte }.toSet(),
                owners = ueCapModule.owners(name),
                disabled = state.disabled[name].orEmpty(),
                bandLimits = if (lte) emptyList() else ueCapModule.bandLimits(name),
                nrBands = if (lte) emptyList() else com.efira.app.modem.sec.UeCapPrefs.nrBands(own),
            )
        }
        ShannonPrefs(files, ueCapModule.modules(), ueCapModule.platformStale(), ueCapModule.unmounted(), profileState)
    }

    /** Applies [off] and [bandLimits] (per file) now; the modem reads them at the restart the caller requests. */
    suspend fun shannonPrefsApply(
        off: Map<String, Set<com.efira.app.modem.sec.UeCapPrefs.Pref>>,
        bandLimits: Map<String, List<com.efira.app.modem.sec.UeCapPrefs.BandLimit>> = emptyMap(),
    ) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        for (file in (off.keys + bandLimits.keys).distinct()) {
            val prefs = off[file].orEmpty()
            val limits = bandLimits[file].orEmpty()
            ueCapModule.setPrefs(file, prefs, limits, now = true)
            val saidPrefs = if (prefs.isEmpty()) "all on" else com.efira.app.modem.sec.UeCapPrefs.Pref.entries.filter { it in prefs }.joinToString(", ") { it.title } + " off"
            val saidLimits = limits.filter { it.active }.joinToString(", ") { lim ->
                "n${lim.band}(" + listOfNotNull(
                    lim.dlMimo.takeIf { it > 0 }?.let { "DL${it}L" },
                    lim.ulMimo.takeIf { it > 0 }?.let { "UL${it}L" },
                    lim.maxBw.takeIf { it > 0 }?.let { "${it}MHz" },
                ).joinToString("/") + ")"
            }
            val msg = if (saidLimits.isEmpty()) saidPrefs else "$saidPrefs; $saidLimits"
            live.value?.addNote(System.currentTimeMillis(), 0, "Data preferences, $file: $msg")
        }
    }

    /** Switches `ap_plmn_mapping.binarypb` to [profile] (null restores the original file). */
    suspend fun shannonProfileApply(
        profile: com.efira.app.modem.sec.UeCapMapping.Profile?,
        allNetworks: Boolean,
        simPlmns: List<String>,
    ) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val mapFile = com.efira.app.modem.sec.UeCapMapping.FILE_NAME
        if (profile == null) {
            ueCapModule.remove(mapFile)
            live.value?.addNote(System.currentTimeMillis(), 0, "UE capability profile: restored original mapping")
            return@withContext
        }
        val loaded = ueCapModule.load(mapFile)
        val encoded = if (allNetworks && profile.name == "PLATFORM") {
            com.efira.app.modem.sec.UeCapMapping.platformForAll()
        } else {
            val codes = simPlmns.mapNotNull { plmn ->
                val parts = plmn.split('-')
                if (parts.size == 2) com.efira.app.modem.sec.UeCapMapping.encodePlmn(parts[0], parts[1]) else null
            }
            if (codes.isEmpty() || profile.name == "PLATFORM" && allNetworks) {
                com.efira.app.modem.sec.UeCapMapping.platformForAll()
            } else {
                com.efira.app.modem.sec.UeCapMapping.forCarrier(loaded.base, codes, profile.confId, profile.name)
            }
        }
        ueCapModule.save(mapFile, encoded, loaded.base, now = true)
        val scope = if (allNetworks || simPlmns.isEmpty()) "all networks" else simPlmns.joinToString(", ")
        live.value?.addNote(System.currentTimeMillis(), 0, "UE capability profile: ${profile.name} ($scope)")
    }

    private fun noteNv(what: List<String>, result: com.efira.app.modem.sec.NvWriteResult) {
        val shown = what.take(6).joinToString(", ") + if (what.size > 6) " +${what.size - 6}" else ""
        live.value?.addNote(System.currentTimeMillis(), 0, "NV $shown" + if (result.ok) "" else " — failed: ${result.failed.joinToString(", ")}")
    }

    /**
     * MediaTek's card reads, one at a time: a read the page left running when another SIM was picked would otherwise
     * send its commands between the next read's, and the helper would turn the AT channel to and fro for each.
     */
    private val mediatekCards = kotlinx.coroutines.sync.Mutex()

    /**
     * Info for a UNISOC phone: the log's chip and firmware, the phone's identifiers, and the SIM's operator, APNs and
     * carrier-config switches. Only what the log, Shizuku telephony and Android answer; never writes.
     */
    suspend fun unisocDetails(slot: Int): com.efira.app.modem.unisoc.UnisocDetails = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val subscription = runCatching { subscriptionOf(slot) }.getOrNull()
        val manager = context.getSystemService(TelephonyManager::class.java)
        val telephony = subscription?.let { id -> runCatching { manager?.createForSubscriptionId(id) }.getOrNull() }
        @SuppressLint("MissingPermission")
        fun <T> read(block: () -> T?): T? = runCatching(block).getOrNull()
        val subInfo = subscription?.let { id ->
            runCatching { context.getSystemService(SubscriptionManager::class.java)?.getActiveSubscriptionInfo(id) }.getOrNull()
        }
        val identity = subscription?.let { id ->
            runCatching { com.efira.app.modem.shizuku.ShellCalls.deviceIdentity(id, slot, telephonyGate()) }.getOrNull()
        }
        val registry = shellNow.linksOf(slot)
        val androidLinks = subscription?.let { id -> android.extras.connections()[id].orEmpty() }.orEmpty()
        val links = if (androidLinks.isNotEmpty()) androidLinks.namedBy(registry) else registry
        val config = subscription?.let(android.extras::config)
        com.efira.app.modem.unisoc.UnisocDetails(
            chip = shellNow.unisocLogChip,
            firmware = shellNow.unisocLogFirmware ?: unisoc.status?.firmware?.takeIf { it.isNotEmpty() },
            baseband = Build.getRadioVersion()?.takeIf { it.isNotEmpty() },
            imei = identity?.imei,
            imeisv = identity?.imeisv,
            simCarrier = subInfo?.carrierName?.toString()?.takeIf { it.isNotBlank() },
            simOperator = read { telephony?.simOperatorName }?.takeIf { it.isNotBlank() },
            simPlmn = read { telephony?.simOperator }?.takeIf { it.isNotBlank() },
            simCountry = read { telephony?.simCountryIso }?.takeIf { it.isNotBlank() },
            networkOperator = read { telephony?.networkOperatorName }?.takeIf { it.isNotBlank() },
            networkPlmn = read { telephony?.networkOperator }?.takeIf { it.isNotBlank() },
            networkCountry = read { telephony?.networkCountryIso }?.takeIf { it.isNotBlank() },
            roaming = read { telephony?.isNetworkRoaming },
            links = links,
            carrierConfig = config,
            logFile = shellNow.unisocLogFile,
            blocks = shellNow.unisocLogBlocks,
            records = shellNow.unisocLogRecords,
        )
    }

    /** What the operator's configuration on the phone allows the SIM in [slot]; null where Android gives none. */
    suspend fun carrierFacts(slot: Int): CarrierFacts? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        runCatching { subscriptionOf(slot) }.getOrNull()?.let(android.extras::config)
    }

    /** Modem, IMS and SIM file details (root, Qualcomm; read-only). */
    suspend fun details(slot: Int): com.efira.app.modem.qc.ModemDetails = kotlinx.coroutines.withContext(Dispatchers.IO) {
        // Without root: only the SIM files, read as the shell user through telephony.
        if (throughShell) {
            val sim = journaled("SIM read", slot) { com.efira.app.modem.shizuku.ShellSim.read(subscriptionOf(slot)) }
            return@withContext com.efira.app.modem.qc.ModemDetails(null, null, sim, System.currentTimeMillis())
        }
        // Shannon and UNISOC have no QMI UIM service: read SIM files through telephony as the shell user.
        if (state.value.source == SourceKind.SHANNON || state.value.source == SourceKind.UNISOC) {
            val gate = telephonyGate()
            val sim = journaled("SIM read", slot) { com.efira.app.modem.shizuku.ShellSim.read(subscriptionOf(slot), gate) }
            return@withContext com.efira.app.modem.qc.ModemDetails(null, null, sim, System.currentTimeMillis())
        }
        // MediaTek: `+CRSM` on the helper's AT channel, turned to the other SIM's side for that SIM. Where that fails
        // (the RIL's sockets speak for one SIM), telephony as the shell user, through Shizuku or root.
        if (state.value.source == SourceKind.MEDIATEK || heldByRoot) {
            val sim = mediatekCards.withLock {
                journaled("SIM read", slot) {
                    if (slot == com.efira.app.modem.mtk.MediatekSource.mainSlot()) {
                        mediatek.sim()
                    } else {
                        try {
                            mediatek.otherSim()
                        } catch (failure: java.io.IOException) {
                            ModemJournal.add("SIM read: SIM ${slot + 1} not through the AT channel (${failure.message ?: failure.javaClass.simpleName}), so through telephony", slot)
                            com.efira.app.modem.shizuku.ShellSim.read(subscriptionOf(slot), telephonyGate())
                        }
                    }
                }
            }
            return@withContext com.efira.app.modem.qc.ModemDetails(null, null, sim, System.currentTimeMillis())
        }
        val base = journaled("Modem details read", slot) { qc.details(slot) }
        // Transmit limits (kernel thermal + QMI SAR) and the modem's policy (EFS).
        val limits = runCatching {
            val thermal = if (remoteQualcommActive) "" else com.efira.app.modem.qc.RootShell.run(com.efira.app.modem.qc.TxLimits.SCRIPT)?.out.orEmpty()
            com.efira.app.modem.qc.TxLimits.parse(thermal, qc.sarState())
        }.getOrNull()
        val policy = runCatching {
            fun text(path: String) = qc.efsRead(path, 32_768)?.toString(Charsets.UTF_8)
            com.efira.app.modem.qc.ModemPolicy.of(
                limited = qc.efsRead(com.efira.app.modem.qc.ModemPolicy.LIMITED_BANDS, 8_192),
                currentMcc = qc.efsRead(com.efira.app.modem.qc.ModemPolicy.CURRENT_MCC, 16),
                lteFeatures = text(com.efira.app.modem.qc.ModemPolicy.LTE_FEATURES),
                rules = com.efira.app.modem.qc.ModemPolicy.RULE_FILES.associateWith { runCatching { text(it) }.getOrNull() },
                hardwareLte = qc.hardwareBands["lte"].orEmpty().toSet(),
                hardwareNr = qc.hardwareBands["nr"].orEmpty().toSet(),
                serving = base.sim?.home?.let { "${it.mcc}-${it.mnc}" },
            )
        }.getOrNull()
        val license = runCatching { qc.diagLicense() }.getOrNull()
        val frontEnd = runCatching { qc.rfFrontEnd() }.getOrNull()
        com.efira.app.modem.qc.ModemDetails(base.dms, base.ims, base.sim, base.at, license, limits, policy, frontEnd)
    }

    /** The modem's capability settings files, decoded (root, Qualcomm; read-only). */
    suspend fun efsDecoded(): List<com.efira.app.modem.qc.EfsMisc.Item> = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("EFS settings read") { qc.efsDecoded() } }

    /** Lists a directory of the modem's file system (root, Qualcomm; read-only). */
    suspend fun efsList(path: String): com.efira.app.modem.qc.EfsListing = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("EFS list of $path") { qc.efsListing(path) } }

    /** Reads up to [max] bytes of a modem file, null if absent (root, Qualcomm); [listed]: its listed size. */
    suspend fun efsRead(path: String, max: Int = 65_536, listed: Int? = null): ByteArray? =
        kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("EFS read of $path") { qc.efsRead(path, max, listed) } }

    /** Stat of a modem file system path; null when nothing is there. */
    suspend fun efsStat(path: String): com.efira.app.modem.qc.EfsStat? = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("EFS stat of $path") { qc.efsStat(path) } }

    /** Editor backend (root, Qualcomm): writes anywhere with the helper's flag; originals kept for undo (EfsEdits). */
    private val efsStore = object : com.efira.app.modem.qc.EfsStore {
        override fun list(path: String) = qc.efsListing(path)
        override fun stat(path: String) = qc.efsStat(path)
        override fun read(path: String, max: Int, listed: Int?) = qc.efsRead(path, max, listed)
        override fun write(path: String, content: ByteArray, item: Boolean) = qc.efsWrite(path, content, item, wide = true)
        override fun delete(path: String, directory: Boolean) = qc.efsDelete(path, wide = true, directory = directory)
        override fun mkdir(path: String) = qc.efsMkdir(path)
        override fun chmod(path: String, mode: Int) = qc.efsChmod(path, mode)
        override fun nvRead(item: Int, slot: Int) = qc.nvItemRead(item, slot)
        override fun nvWrite(item: Int, slot: Int, content: ByteArray) = qc.nvItemWrite(item, slot, content)
    }
    private val localEfsEdits = com.efira.app.modem.qc.EfsEdits(File(context.filesDir, "modem/efs_edits"), efsStore)
    private val remoteEfsEdits = java.util.concurrent.ConcurrentHashMap<String, com.efira.app.modem.qc.EfsEdits>()
    private val efsEdits: com.efira.app.modem.qc.EfsEdits
        get() {
            val id = settings.activeRemoteDeviceId.value?.takeIf { it.isNotEmpty() } ?: return localEfsEdits
            val safe = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return remoteEfsEdits.getOrPut(safe) {
                com.efira.app.modem.qc.EfsEdits(File(context.filesDir, "modem/remote_$safe/efs_edits"), efsStore)
            }
        }

    /** Zips a modem directory tree to [out] (read-only); [progress]: files so far. */
    suspend fun efsZip(path: String, out: java.io.OutputStream, progress: (Int) -> Unit): com.efira.app.modem.qc.EfsExport.Saved =
        kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("EFS zip of $path") { com.efira.app.modem.qc.EfsExport.zip(efsStore, path, out, progress) } }

    /** The modem's answer on the flash sync started by the last editor change. */
    @Volatile
    private var efsSync: com.efira.app.modem.qc.EfsSync? = null

    /** Runs one editor change, then syncs the file system and notes it in the log. */
    private suspend fun <T> efsEdit(what: String, block: () -> T): T = kotlinx.coroutines.withContext(Dispatchers.IO) {
        try {
            journaled("EFS: $what") { block() }
        } finally {
            efsSync = runCatching { qc.efsCommit() }.getOrNull()
            live.value?.addNote(System.currentTimeMillis(), 0, "EFS: $what")
        }
    }

    /** What the editor keeps for undo, newest first. */
    fun efsKept(): List<com.efira.app.modem.qc.EfsKept> = efsEdits.kept()

    fun efsKeptContent(kept: com.efira.app.modem.qc.EfsKept): ByteArray? = efsEdits.content(kept)

    suspend fun efsWrite(path: String, content: ByteArray, item: Boolean) = efsEdit("$path written (${content.size} B)") { efsEdits.write(path, content, item) }

    /** Removes a file or a directory tree; returns how many files went. */
    suspend fun efsRemove(path: String): Int = efsEdit("$path removed") { efsEdits.remove(path) }

    suspend fun efsMakeFolder(path: String) = efsEdit("$path made") { efsEdits.makeFolder(path) }

    /** Sets the permission bits of a file or directory (old ones kept for undo). */
    suspend fun efsChmod(path: String, mode: Int) = efsEdit("$path permissions " + mode.toString(8).padStart(4, '0')) { efsEdits.chmod(path, mode) }

    /** Modem file system space; null where the modem doesn't tell (read-only). */
    suspend fun efsSpace(): com.efira.app.modem.qc.EfsSpace? = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { qc.efsSpace() }.getOrNull() }

    /** Restores kept paths; null when all went, else the first failure. */
    suspend fun efsPutBack(list: List<com.efira.app.modem.qc.EfsKept>): String? = efsEdit("${list.size} put back: " + list.take(6).joinToString(", ") { it.label.substringAfterLast('/') }) { efsEdits.restore(list) }

    /** Forgets the kept originals of these paths; their changes stay. */
    fun efsForget(list: List<com.efira.app.modem.qc.EfsKept>) = efsEdits.forget(list)

    /** Applies item changes ([com.efira.app.modem.qc.EfsImport]) via the editor: per change null, or why it failed. */
    suspend fun efsImport(ops: List<com.efira.app.modem.qc.EfsImport.Op>, progress: (Int) -> Unit): List<String?> = efsEdit("${ops.size} item changes imported") {
        ops.mapIndexed { index, op ->
            progress(index)
            runCatching { if (op.content == null) efsEdits.remove(op.path) else efsEdits.write(op.path, op.content, item = true) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
        }
    }

    /** Whether the last edit is in flash, polling up to [waitMs] (X52: seconds for tens of kB); null if unknown. */
    suspend fun efsAwaitSync(waitMs: Long = 8_000): Boolean? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        efsSync?.await(waitMs, pause = { kotlinx.coroutines.delay(it) }, ask = { token -> runCatching { qc.efsSynced(token) }.getOrNull() })
    }

    /** A SIM's numbered NV item (root, Qualcomm; read-only). */
    suspend fun nvItemRead(item: Int, slot: Int): com.efira.app.modem.qc.NvItem = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("NV $item read", slot) { qc.nvItemRead(item, slot) } }

    /** Writes a numbered NV item through the editor (old value kept); returns the modem's status, 0 = taken. */
    suspend fun nvItemWrite(item: Int, slot: Int, content: ByteArray): Int = efsEdit("NV $item written" + if (slot > 0) " (SIM ${slot + 1})" else "") { efsEdits.writeNv(item, slot, content) }

    /** Sends the service programming code (needed to write NV items); true if taken. */
    suspend fun serviceCode(code: String): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("Service programming code") { qc.serviceCode(code) } }

    /** Sends a raw DIAG packet and returns the answer; the packet is noted in the log. */
    suspend fun diagPacket(packet: ByteArray): ByteArray = kotlinx.coroutines.withContext(Dispatchers.IO) {
        live.value?.addNote(System.currentTimeMillis(), 0, "DIAG packet sent: " + packet.take(8).joinToString("") { "%02x".format(it) } + if (packet.size > 8) "…" else "")
        journaled("DIAG packet") { qc.diagPacket(packet) }
    }

    /** NV items behind RadioSettings (root, Qualcomm), with the app's changes kept for undo. */
    private val radio = com.efira.app.modem.qc.RadioControl(qualcomm, File(context.filesDir, "modem")) {
        SystemSettings.Global.getInt(context.contentResolver, SystemSettings.Global.BOOT_COUNT, 0)
    }
    private fun radioNow(): com.efira.app.modem.qc.RadioControl = if (remoteQualcommActive) {
        com.efira.app.modem.qc.RadioControl(qc, File(context.filesDir, "modem/remote_radio")) { 0 }
    } else {
        radio
    }

    suspend fun radioRead(slot: Int): com.efira.app.modem.qc.RadioControl.State = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("Radio settings read", slot) { radioNow().read(slot) } }

    /** Applies [switches] (radio on), then the NV items of [changes] (radio off about 2 s); noted in the log. */
    suspend fun radioApply(
        slot: Int,
        changes: Map<String, com.efira.app.modem.qc.RadioChoice>,
        switches: Map<String, Boolean> = emptyMap(),
        /** LTE CA combination filter: on or off, and its text; null leaves it. */
        filter: Pair<Boolean, String>? = null,
        /** LTE UL CA and DL 256-QAM (the LTE category held); null leaves it. */
        category: com.efira.app.modem.qc.RadioControl.Category? = null,
        /** Per-band NR MIMO table; null leaves it. */
        mimoBands: List<com.efira.app.modem.qc.NrMimoBand>? = null,
        /** LTE RX chains mask: (changed, mask); null leaves it. */
        rxMask: Pair<Boolean, Int?>? = null,
    ): com.efira.app.modem.qc.RadioControl.Applied =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            fun failed(failure: Throwable) = com.efira.app.modem.qc.RadioControl.Applied(failure.message ?: failure.javaClass.simpleName, false)
            val hasRadio = changes.isNotEmpty() || mimoBands != null || rxMask?.first == true
            val radioCtrl = radioNow()
            var result = if (switches.isEmpty()) com.efira.app.modem.qc.RadioControl.Applied(null, false) else runCatching { radioCtrl.switch(slot, switches) }.getOrElse(::failed)
            if (result.error == null && filter != null) {
                result = runCatching { radioCtrl.filter(slot, filter.first, filter.second, window = category == null && !hasRadio) }.getOrElse(::failed)
            }
            if (result.error == null && category != null) result = runCatching { radioCtrl.category(slot, category) }.getOrElse(::failed)
            if (result.error == null && hasRadio) result = runCatching { radioCtrl.apply(slot, changes, mimoBands, rxMask) }.getOrElse(::failed)
            val said = (switches.entries.map { "${it.key} ${if (it.value) "on" else "off"}" } + listOfNotNull(filter?.let { "lte_ca_filter " + if (it.first) "«${it.second}»" else "off" }) +
                listOfNotNull(category?.let { "lte_ul_ca ${if (it.uplinkCa) "on" else "off"}, lte_dl_256qam ${if (it.dl256) "on" else "off"}" }) +
                listOfNotNull(mimoBands?.let { rows -> "nr_mimo_bands " + if (rows.isEmpty()) "default" else rows.joinToString(";") { "n${it.band}:${it.ul}/${it.dl}" } }) +
                listOfNotNull(rxMask?.takeIf { it.first }?.let { "lte_rx_mask " + (it.second?.let { m -> "0x%02x".format(m) } ?: "default") }) +
                changes.entries.map { "${it.key} ${it.value}" }).joinToString(", ")
            live.value?.addNote(System.currentTimeMillis(), slot, "Radio settings $said" + ((result.error ?: result.note)?.let { " — $it" } ?: ""))
            result
        }

    /** Puts back every radio setting the app changed. */
    suspend fun radioUndo(slot: Int): com.efira.app.modem.qc.RadioControl.Applied = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val result = runCatching { radioNow().undo(slot) }.getOrElse { com.efira.app.modem.qc.RadioControl.Applied(it.message ?: it.javaClass.simpleName, false) }
        live.value?.addNote(System.currentTimeMillis(), slot, "Radio settings put back" + ((result.error ?: result.note)?.let { " — $it" } ?: ""))
        result
    }

    /** Network scan on GSM, UMTS and LTE (no NR), 30 s or more; [onProgress] gets seconds, cancelling stops it. */
    suspend fun networkScan(slot: Int, onProgress: (Int) -> Unit): com.efira.app.modem.qc.NetworkScanResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        // Without root: Android's own scan via Shizuku, which also gives each network's cells.
        if (throughShell) return@withContext shellScan(slot, onProgress)
        val family = activeFamily()
        if (family == SourceKind.MEDIATEK) throw java.io.IOException("MediaTek: the network scan is not available yet")
        if (family == SourceKind.UNISOC) return@withContext shellScan(slot, onProgress)
        // Shannon scans over its AT channel with one answer at the end, so count seconds here.
        if (family == SourceKind.SHANNON) {
            val started = System.currentTimeMillis()
            val ticking = launch {
                while (true) {
                    kotlinx.coroutines.delay(1_000)
                    onProgress(((System.currentTimeMillis() - started) / 1000).toInt())
                }
            }
            try {
                return@withContext kotlinx.coroutines.runInterruptible { shannonNv.scanNetworks() }
            } finally {
                ticking.cancel()
            }
        }
        qc.scanStart(slot, 0x07)
        try {
            while (true) {
                kotlinx.coroutines.delay(1_500)
                val (state, seconds, result) = qc.scanPoll()
                when (state) {
                    "running" -> onProgress(seconds)
                    "done" -> return@withContext result ?: throw java.io.IOException("the scan came back empty")
                    "timeout" -> throw java.io.IOException("the modem did not finish the scan in $seconds s")
                    else -> throw java.io.IOException("the scan stopped ($state)")
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            qc.scanCancel()
            throw cancelled
        }
    }

    /** Telephony as the shell user beside root's own modem access: Shizuku's binder where allowed (one call ~1 ms), else root's shell (~0.1 s a call). */
    internal fun telephonyGate(): com.efira.app.modem.shizuku.Gate = when {
        com.efira.app.modem.shizuku.ShizukuAccess.allowed() -> com.efira.app.modem.shizuku.ShizukuGate
        com.efira.app.modem.shizuku.RootLender.allowed() -> com.efira.app.modem.shizuku.RootLender.gate
        else -> throw java.io.IOException("telephony is reached through root or Shizuku, and neither is given")
    }

    /** One command run beside [telephonyGate]'s calls: by Shizuku, or by root as itself, which sees every process. */
    internal fun shellCommand(command: String): String =
        if (com.efira.app.modem.shizuku.ShizukuAccess.allowed()) com.efira.app.modem.shizuku.ShizukuShell.exec(command)
        else com.efira.app.modem.qc.RootShell.run(command)?.out ?: throw java.io.IOException("no su on this phone")

    /** Each SIM's IMS from Android's IMS service (Shannon), by slot; null where it was not read. */
    suspend fun shannonIms(): List<Pair<Int, com.efira.app.modem.qc.ImsStatus?>> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val gate = runCatching { telephonyGate() }.getOrNull()
        state.value.sims.map { it.sim }.filter { it.slot >= 0 }.sortedBy { it.slot }.map { sim ->
            sim.slot to runCatching {
                journaled("IMS read", sim.slot) { com.efira.app.modem.shizuku.ShellCalls.ims(sim.subscriptionId, gate ?: telephonyGate()) }
            }.getOrNull()
        }
    }

    private fun subscriptionOf(slot: Int): Int = state.value.sims.firstOrNull { it.sim.slot == slot }?.sim?.subscriptionId
        ?: throw java.io.IOException("no SIM is read in slot ${slot + 1}")

    private suspend fun shellScan(slot: Int, onProgress: (Int) -> Unit): com.efira.app.modem.qc.NetworkScanResult {
        val subscription = subscriptionOf(slot)
        val telephony = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subscription)
        // Home, equivalent home (e.g. 26203 and 26207 on one card) and forbidden PLMNs: from the card, plus Android's
        // (which may hide them).
        val card = runCatching { com.efira.app.modem.shizuku.ShellSim.read(subscription) }.getOrNull()
        fun codes(list: List<com.efira.app.modem.qc.SimPlmn>?) = list.orEmpty().map { it.mcc + it.mnc }
        @SuppressLint("MissingPermission")
        val home = listOfNotNull(runCatching { telephony?.simOperator }.getOrNull()).filter { it.length >= 5 }.toSet() + codes(listOfNotNull(card?.home)) + codes(card?.ehplmn) +
            if (Build.VERSION.SDK_INT >= 31) runCatching { telephony?.equivalentHomePlmns }.getOrNull().orEmpty() else emptyList()
        @SuppressLint("MissingPermission")
        val forbidden = runCatching { telephony?.forbiddenPlmns }.getOrNull().orEmpty().toSet() + codes(card?.fplmn)
        val result = journaled("Network scan", slot) { com.efira.app.modem.shizuku.ShellCalls.scan(subscription, home, forbidden, onProgress) }
        for (network in result.networks) BandRegion.of(network.mcc)?.let { seenBands.add(network.cells, it) }
        seenChannels.add(result.networks.flatMap { it.cells }, null)
        live.value?.addNote(System.currentTimeMillis(), slot, "Network scan (Shizuku): ${result.networks.size} networks, ${result.networks.sumOf { it.cells.size }} cells")
        return result
    }

    private val localEfsSnapshots = com.efira.app.modem.qc.EfsSnapshots(File(context.filesDir, "modem/efs_snapshots"))
    private val remoteEfsSnapshots = java.util.concurrent.ConcurrentHashMap<String, com.efira.app.modem.qc.EfsSnapshots>()
    private val efsSnapshots: com.efira.app.modem.qc.EfsSnapshots
        get() {
            val id = settings.activeRemoteDeviceId.value?.takeIf { it.isNotEmpty() } ?: return localEfsSnapshots
            val safe = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return remoteEfsSnapshots.getOrPut(safe) {
                com.efira.app.modem.qc.EfsSnapshots(File(context.filesDir, "modem/remote_$safe/efs_snapshots"))
            }
        }

    private val efsReader = object : com.efira.app.modem.qc.EfsSnapshots.Reader {
        override fun list(path: String) = qc.efsList(path)
        override fun read(path: String) = qc.efsRead(path)
        override fun read(path: String, listed: com.efira.app.modem.qc.EfsEntry) = qc.efsRead(path, com.efira.app.modem.qc.EfsSnapshots.MAX_READ, listed.size)
    }

    fun efsSnapshotList(): List<com.efira.app.modem.qc.EfsSnapshotInfo> = efsSnapshots.list()

    /** Reads the whole EFS and keeps it as a snapshot; [progress]: files read so far. */
    suspend fun efsSnapshot(progress: (Int) -> Unit): com.efira.app.modem.qc.EfsSnapshotInfo =
        kotlinx.coroutines.withContext(Dispatchers.IO) { efsSnapshots.take(efsReader, progress) }

    /** Changes since [base]: takes (and keeps) a fresh snapshot and compares. */
    suspend fun efsCompare(base: com.efira.app.modem.qc.EfsSnapshotInfo, progress: (Int) -> Unit): List<com.efira.app.modem.qc.EfsChange> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val before = efsSnapshots.load(base)
            val now = efsSnapshots.take(efsReader, progress)
            com.efira.app.modem.qc.EfsSnapshots.diff(before, efsSnapshots.load(now))
        }

    fun efsSnapshotDelete(info: com.efira.app.modem.qc.EfsSnapshotInfo) = efsSnapshots.delete(info)

    /** Backups of the modem's partitions in the logs folder under `backups` (root; Qualcomm, Shannon, MediaTek). */
    val partitionBackups = com.efira.app.modem.qc.PartitionBackups(context, scope) { logs.folder }

    /** MediaTek: the modem's NVRAM records, read through the modem (root). */
    val mtkNvram by lazy {
        com.efira.app.modem.mtk.MtkNvram(mediatek, scope, partitionBackups, File(context.filesDir, "modem/mtk_nvram_kept.json")) { text ->
            live.value?.addNote(System.currentTimeMillis(), 0, text)
        }
    }

    /** MediaTek without root: NVRAM read through the logger's filter and the log, as the shell user. */
    val mtkNvramShell by lazy {
        com.efira.app.modem.mtk.MtkNvram(mediatekLog, scope, partitionBackups, File(context.filesDir, "modem/mtk_nvram_kept.json")) { text ->
            live.value?.addNote(System.currentTimeMillis(), 0, text)
        }
    }

    /**
     * Puts [changes] back as the snapshot had them (only [com.efira.app.modem.qc.EfsChange.restorable] ones): low
     * power, writes or deletes, EFS sync, online. Most items are read at modem start, so restart after. Null on
     * success, else what failed.
     */
    suspend fun efsRestore(changes: List<com.efira.app.modem.qc.EfsChange>): String? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val chosen = changes.filter { it.restorable }
        if (chosen.isEmpty()) return@withContext null
        var failure: String? = null
        try {
            qc.modemMode(lowPower = true)
            Thread.sleep(1_200)
            for (change in chosen) {
                val old = change.before
                try {
                    if (old?.content == null) qc.efsDelete(change.path) else qc.efsWrite(change.path, old.content, item = old.type == 15)
                } catch (error: Exception) {
                    failure = failure ?: "${change.path}: ${error.message ?: error.javaClass.simpleName}"
                }
            }
            qc.efsCommit()
        } catch (error: Exception) {
            failure = failure ?: (error.message ?: error.javaClass.simpleName)
        } finally {
            runCatching { qc.modemMode(lowPower = false) }.onFailure { failure = failure ?: (it.message ?: "online failed") }
        }
        live.value?.addNote(System.currentTimeMillis(), 0, "EFS restored from a snapshot: " + chosen.joinToString(", ") { it.path.substringAfterLast('/') } + (failure?.let { " — $it" } ?: ""))
        failure
    }

    /** LTE cells in the modem's acquisition database for a SIM, newest first (root, Qualcomm). */
    suspend fun knownCells(slot: Int): List<com.efira.app.modem.qc.KnownCell> = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("Known cells read", slot) { qc.knownCells(slot) } }

    /** Carrier configurations (MBN) loaded and in use per SIM (root, Qualcomm). */
    suspend fun mbnRead(): com.efira.app.modem.qc.MbnState = kotlinx.coroutines.withContext(Dispatchers.IO) { journaled("MBN read") { qc.mbnRead() } }

    /** Selects a SIM's carrier configuration (the modem restarts); null on success, else the error. */
    suspend fun mbnSelect(slot: Int, id: String, name: String?): String? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val failure = runCatching { qc.mbnSelect(slot, id) }.getOrElse { it.message ?: it.javaClass.simpleName }
        if (failure == null) modemRestarting()
        live.value?.addNote(System.currentTimeMillis(), slot, "MBN ${name ?: id}" + (failure?.let { " — $it" } ?: ""))
        failure
    }

    /** Slots whose channel lock awaits a modem restart that failed; cleared by the next one that works. */
    private val channelPending: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * SIM 2's whole-channel LTE lock ([channels]; empty releases): NV item, then a modem restart (about a minute
     * without service on both SIMs) shown in [restart]. Null on success, else the error.
     */
    private suspend fun lteChannelOnRestart(slot: Int, channels: List<Int>): String? =
        qc.lteChannelItem(slot, channels) ?: modemStartFor(slot, "the channel lock")

    /**
     * The GSM and 3G locks, blocked GSM cells and blocked LTE channels of a Qualcomm modem, which are no QMI preference:
     * what [command] asks of them, null when done or nothing is, else the error. A 3G lock and a change of the LTE
     * channels take a modem restart, and so does a GSM lock while the SIM is not on GSM.
     */
    private suspend fun qualcommOlder(slot: Int, command: ForcingCommand?): String? {
        suspend fun wcdma(channel: Int?, stay: Boolean): String? {
            val now = runCatching { qc.olderHeld(slot) }.getOrNull()
            if (now != null && now.wcdma == channel && (now.stay == true) == stay) return null
            return qc.wcdmaItem(slot, channel, stay) ?: modemStartFor(slot, "the 3G lock")
        }
        suspend fun lte(channels: List<Int>): String? = when (qc.lteBlocked(slot)?.toSet()) {
            null -> "this modem has no list of LTE channels to avoid"
            channels.toSet() -> null
            else -> qc.lteBlockItem(slot, channels) ?: modemStartFor(slot, "the list of LTE channels")
        }
        suspend fun gsm(channels: List<Int>): String? {
            val done = qc.gsmLock(slot, channels)
            return done.error ?: if (done.read) null else modemStartFor(slot, "the GSM lock")
        }
        return when (command) {
            is ForcingCommand.LockCellOf -> when (command.rat) {
                Rat.GSM -> gsm(command.channels)
                Rat.WCDMA -> wcdma(command.channel, command.stay)
                else -> "this modem has no ${command.rat.label} lock of this kind"
            }
            is ForcingCommand.ReleaseCellOf -> if (command.rat == Rat.GSM) gsm(emptyList()) else wcdma(null, false)
            is ForcingCommand.BlockGsm -> qc.blockGsm(slot, command.cells)
            is ForcingCommand.BlockLte -> lte(command.channels)
            is ForcingCommand.ClearAll -> listOfNotNull(
                if (command.state.lteBlocked.isNullOrEmpty()) null else lte(emptyList()),
                if (command.state.gsmBlocked.isNullOrEmpty()) null else qc.blockGsm(slot, emptyList()),
                if (command.state.gsmCells.isNullOrEmpty()) null else gsm(emptyList()),
                if (command.state.wcdmaCells.isNullOrEmpty() && command.state.wcdmaStay != true) null else wcdma(null, false),
            ).joinToString("; ").ifEmpty { null }
            else -> null
        }
    }

    /** Restarts the modem so that it reads what was just written ([what]); null on success, else the error. */
    private suspend fun modemStartFor(slot: Int, what: String): String? {
        channelPending += slot
        // Where the modem can't be restarted alone the lock waits for the phone's restart, as the page says.
        if (restartRefusal() != null) return null
        val started = System.currentTimeMillis()
        restartState.value = RestartStatus(true, started)
        val failure = restartModem(slot) { stage -> restartState.value = RestartStatus(true, started, stage = stage) }
        restartState.value = RestartStatus(false, started, ((System.currentTimeMillis() - started) / 1000).toInt(), failure)
        return failure?.let { "$what is written, but the modem reads it only when it starts and restarting it failed: $it" }
    }

    /** A modem restart: running since [startedAt] (at [stage] when known), or how it ended. */
    data class RestartStatus(
        val running: Boolean,
        val startedAt: Long,
        val seconds: Int? = null,
        val error: String? = null,
        val stage: com.efira.app.modem.qc.QualcommSource.RestartStage? = null,
    )

    private val restartState = MutableStateFlow<RestartStatus?>(null)

    /** The last modem restart requested (null: none yet). */
    val restart: StateFlow<RestartStatus?> get() = restartState

    private val restartBlockState = MutableStateFlow<String?>(null)
    private val restartModeState = MutableStateFlow<String?>(null)

    /**
     * Why this phone can't restart the modem alone: over DIAG (Qualcomm with root) the kernel would take the whole
     * phone down, or doesn't say. Null where it can, on other modems and until [checkRestart].
     */
    val restartBlock: StateFlow<String?> get() = restartBlockState

    /** Short kernel SSR label (e.g. `msm_subsys: RELATED`), read alongside [restartBlock]. */
    val restartMode: StateFlow<String?> get() = restartModeState

    /** The kernel's answer ([QualcommSource.restartCheck]), read once per app run; [restartProbed] once read. */
    @Volatile private var restartProbe: String? = null
    @Volatile private var restartModeProbe: String? = null
    @Volatile private var restartProbed = false

    /** Reads [restartBlock] and [restartMode] for the way the modem restarts now. */
    suspend fun checkRestart() {
        kotlinx.coroutines.withContext(Dispatchers.IO) { restartRefusal() }
    }

    /** [restartBlock] for the way the modem restarts now, read when needed; null where it isn't over DIAG. */
    private fun restartRefusal(): String? {
        if (remoteQualcommActive) {
            restartBlockState.value = null
            return null
        }
        val overDiag = !(throughShell || menuless.value) && activeFamily() == SourceKind.QUALCOMM
        // Asking `su` before the user granted root would raise the root manager's prompt.
        if (!overDiag || com.efira.app.modem.qc.RootShell.access.value != com.efira.app.modem.qc.RootAccess.GRANTED) {
            restartBlockState.value = null
            restartModeState.value = null
            return null
        }
        if (!restartProbed) {
            val checked = runCatching { qualcomm.restartCheck() }
            restartProbe = checked.fold(onSuccess = { it.refusal }, onFailure = { it.message ?: it.javaClass.simpleName })
            restartModeProbe = checked.getOrNull()?.label
            restartProbed = true
        }
        restartBlockState.value = restartProbe
        restartModeState.value = restartModeProbe
        return restartProbe
    }

    /** Starts a modem restart in the monitor's scope, so it outlives the UI that asked; does nothing while one runs. */
    fun startRestart(slot: Int) {
        if (restartState.value?.running == true) return
        val started = System.currentTimeMillis()
        restartState.value = RestartStatus(true, started)
        scope.launch {
            val failure = restartModem(slot) { stage -> restartState.value = RestartStatus(true, started, stage = stage) }
            restartState.value = RestartStatus(false, started, ((System.currentTimeMillis() - started) / 1000).toInt(), failure)
        }
    }

    /**
     * Restarts only the modem: Qualcomm by MPSS restart (about 45 s without service), Shannon or no-root by telephony's
     * modem reboot. Waits for it and notes it in the log; null on success, else the error.
     */
    suspend fun restartModem(
        slot: Int = 0,
        onStage: (com.efira.app.modem.qc.QualcommSource.RestartStage) -> Unit = {},
    ): String? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        var platform: String? = null
        val family = activeFamily()
        val failure = if (throughShell || (!remoteQualcommActive && menulessNow())) {
            // Telephony's modem reboot via Shizuku (else the SIM's radio off and on), or via root's shell user without
            // the menu.
            shellForcing.restartModem(slot).also { if (it == null) modemRestarting() }
        } else if (family == SourceKind.SHANNON) {
            // Combination files swapped since the modem last asked reach it only via a fresh shared_modem_platform.
            platform = runCatching {
                if (ueCapModule.platformStale()) {
                    onStage(com.efira.app.modem.qc.QualcommSource.RestartStage.RELOADING_UECAP)
                    ueCapModule.restartPlatform()
                    "combination files read again"
                } else {
                    null
                }
            }.getOrElse { "combination files not read again: " + (it.message ?: it.javaClass.simpleName) }
            runCatching { if (shannonForcing.restartModem(slot, onStage)) null else "telephony would not restart the modem" }.getOrElse { it.message ?: it.javaClass.simpleName }
        } else if (family == SourceKind.MEDIATEK) {
            "MediaTek: the modem restart is not available yet"
        } else if (family == SourceKind.UNISOC) {
            shellForcing.restartModem(slot).also { if (it == null) modemRestarting() }
        } else {
            restartRefusal() ?: runCatching {
                qc.restartModem { stage ->
                    // The modem answers again; its radio is still to be turned off and on.
                    if (stage == com.efira.app.modem.qc.QualcommSource.RestartStage.REATTACHING) modemStarts.update { it + 1 }
                    onStage(stage)
                }
            }.getOrElse { it.message ?: it.javaClass.simpleName }
        }
        live.value?.addNote(started, slot, "Modem restart" + (platform?.let { " ($it)" } ?: "") + (failure?.let { " — $it" } ?: ""))
        // Radio settings and channel locks waiting for a modem start have had it.
        if (failure == null) {
            modemStarts.update { it + 1 }
            radio.restarted()
            channelPending.clear()
        }
        failure
    }

    /** Cycles the radio through low power / flight mode and back online; null on success, else the error. */
    suspend fun cycleRadio(slot: Int = 0): String? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val failure = runCatching {
            when (activeFamily()) {
                SourceKind.SHANNON -> {
                    shannonForcing.cycleRadio(slot)
                    null
                }
                SourceKind.QUALCOMM -> qc.cycleRadio()
                else -> NOT_ON_THIS_MODEM
            }
        }.getOrElse { it.message ?: it.javaClass.simpleName }
        live.value?.addNote(System.currentTimeMillis(), slot, "Radio off/on" + (failure?.let { " — $it" } ?: ""))
        failure
    }

    /** Restarts shared_modem_platform so it re-reads combination files; null on success, else the error. */
    suspend fun restartShannonPlatform(): String? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val failure = runCatching { ueCapModule.restartPlatform() }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
        live.value?.addNote(System.currentTimeMillis(), 0, "shared_modem_platform restarted" + (failure?.let { " — $it" } ?: ""))
        failure
    }

    /** Read-only summary of active Shannon restrictions (cfg.db, NV, ap_plmn_mapping overlay). */
    suspend fun shannonLimits(): List<com.efira.app.modem.qc.ActiveLimit> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (!com.efira.app.modem.sec.ShannonNv.pixel) return@withContext emptyList()
        com.efira.app.modem.sec.ShannonLimits.read(context, shannonNv, ueCapModule, shannonCombos, currentSimPlmns())
    }

    /** Flushes pending EFS writes to flash and waits for completion. */
    suspend fun flushEfs(): com.efira.app.modem.qc.QualcommSource.EfsFlushResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (familyNow() != SourceKind.QUALCOMM) throw java.io.IOException(NOT_ON_THIS_MODEM)
        val result = qc.flushEfs()
        val detail = when {
            result.alreadyClean -> "already clean"
            result.synced == true -> "done (${result.elapsedMs} ms)"
            result.synced == false -> "still pending"
            else -> "sent"
        }
        live.value?.addNote(System.currentTimeMillis(), 0, "EFS sync: $detail")
        result
    }

    /** Why diagnostics aren't read while root reading is on; null while they are. */
    val diagProblem: String? get() = qcOrNull?.diagProblem

    /** SIMs whose carriers are not coming though diagnostics are read, by slot. */
    val carrierGaps: StateFlow<Map<Int, com.efira.app.modem.qc.CarrierGap>> get() = qcOrNull?.carrierGaps ?: qualcomm.carrierGaps

    /** Newest raw log payloads of the diagnostics helper ([QualcommSource.diagRaws]). */
    fun diagRaws(): String? = when {
        state.value.source != SourceKind.QUALCOMM -> null
        settings.activeRemoteDevice?.type == com.efira.app.remotemodem.RemoteDeviceType.QUALCOMM -> remoteQualcomm.raws()
        readsWithoutRoot -> samsungLog.raws()
        else -> qualcomm.diagRaws()
    }

    /** Stops everything: readings end, root helpers quit (the vendor's DM daemon comes back), the log is flushed. */
    fun halt(): Job? {
        halted.value = true
        if (motoLogHere) motoLog.stop()
        serving = false
        shannon.shutdown()
        if (samsungLogHere) samsungLog.shutdown()
        shannonForcing.shutdown()
        mediatek.shutdown()
        mediatekLog.shutdown()
        remoteMediatek.shutdown()
        remoteQualcomm.shutdown()
        unisoc.shutdown()
        samsungWindow.stop()
        // A last raw sample while the helper is still up (in the background: it may wait for a read), then it quits.
        return endSession { ended ->
            ended?.let { sampleRaws(it, all = true, stopping = true) }
            qualcomm.shutdown()
        }
    }

    /**
     * Before the app restarts ([why], e.g. "the update to v1.1 (2345)"): halts like [halt] and ends the log so the next
     * one, in this run ([resume]) or the next, continues it. The job closes the log; null if none.
     */
    fun handOver(why: String): Job? {
        val at = System.currentTimeMillis()
        synchronized(sessionLock) { live.value }?.let { session ->
            session.addApp(at, -1, "The log ends here for $why; it goes on in the next log")
            logs.goesOnAfter(session.file, why)
        }
        return halt()
    }

    /** Called when the modem service starts: reading and the log go on in the background. */
    fun resume() {
        halted.value = false
        serving = true
    }

    /** True while the modem service runs and keeps reading and logging. */
    private var serving: Boolean
        get() = servingState.value
        set(value) {
            servingState.value = value
        }
    private val servingState = MutableStateFlow(false)

    /** True while the modem service reads and logs in the background. */
    val recording: StateFlow<Boolean> get() = servingState

    /**
     * A fresh app start, not a return under the running service: a new log begins (the process can outlive the app).
     */
    fun opened() {
        if (!serving) endSession()
        // Ask for root at once, so the modem is read with it from the start.
        scope.launch(Dispatchers.IO) { com.efira.app.modem.qc.RootShell.ask() }
    }

    /** Ends the recorded session, leaving its file unsaved; [first] runs before the log closes, even with none. */
    private fun endSession(first: ((ModemSession?) -> Unit)? = null): Job? {
        val ended = synchronized(sessionLock) { live.value?.also { live.value = null } }
        if (ended == null && first == null) return null
        if (ended != null) changes.update { it + 1 }
        return scope.launch(Dispatchers.IO) {
            first?.let { runCatching { it(ended) } }
            ended ?: return@launch
            closeLog(ended)
            runCatching { logs.prune() }
        }
    }

    /** Root reading switched off: tell the helpers to quit instead of waiting for their idle exit. */
    fun rootSwitchedOff() {
        qualcomm.shutdown()
        shannon.shutdown()
        if (samsungLogHere) samsungLog.shutdown()
        shannonForcing.shutdown()
        mediatek.shutdown()
        mediatekLog.shutdown()
        remoteMediatek.shutdown()
        remoteQualcomm.shutdown()
        unisoc.shutdown()
        samsungWindow.stop()
    }

    /** The MediaTek helper's report on itself and the modem log; null until it ran. */
    val mediatekStatus: com.efira.app.modem.mtk.MediatekStatus? get() = mediatekNow.status

    private val mediatekNow get() = if (mediatekLogState.value != com.efira.app.modem.mtk.MediatekSource.LogState.Off) mediatekLog else mediatek

    /** The MediaTek modem log so far and the helper's own account, for the debug archive. */
    fun mediatekRaw(): ByteArray? = if (state.value.source == SourceKind.MEDIATEK) runCatching { mediatekNow.raw() }.getOrNull() else null

    fun mediatekState(): String? = if (state.value.source == SourceKind.MEDIATEK || heldByRoot || mediatekNow === mediatekLog) mediatekNow.stateJson() else null

    /** The modem's answers to read-only forcing queries, for the debug archive. */
    fun mediatekAnswers(): String? = if (state.value.source == SourceKind.MEDIATEK && !readsWithoutRoot || heldByRoot) runCatching { mediatek.answers() }.getOrNull() else null

    /** MediaTek records the helper kept (last of each measurement, recent events / OTA) as JSON. */
    fun mediatekRecords(): String? = if (state.value.source == SourceKind.MEDIATEK) mediatekNow.records() else null

    /** The UNISOC helper's live status and state JSON for diagnostics and debug archives. */
    val unisocStatus: com.efira.app.modem.unisoc.UnisocStatus? get() = unisoc.status
    fun unisocState(): String? = if (state.value.source == SourceKind.UNISOC) unisoc.stateJson() else null

    /** Shannon records of a length the helper does not know, for the debug archive; null when there were none. */
    fun shannonOddRecords(): String? {
        if (state.value.source != SourceKind.SHANNON) return null
        val source = if (samsungLogHere && samsungLog.readsLog) samsungLog as? com.efira.app.modem.sec.ShannonSource else shannon
        return runCatching { source?.oddRecords() }.getOrNull()
    }

    /** Shannon firmware as its diagnostic monitor names it; null until read. */
    val shannonFirmware: String? get() = shannon.firmware

    /** Names a past reading like a live one; [files] false for an anonymous log, whose identities are made up. */
    fun named(reading: Reading?, place: LatLon?, files: Boolean = true): ModemState =
        if (reading == null) ModemState(location = place) else name(reading, place, cellFiles?.index?.value?.takeIf { files } ?: FileCellIndex.EMPTY)

    private fun name(reading: Reading, place: LatLon?, files: FileCellIndex): ModemState {
        val snapshot = when (reading) {
            is Reading.Stopped -> return ModemState(waiting = false, blocked = reading.reason, location = place)
            is Reading.Cells -> reading.snapshot
        }
        val details = cellFiles?.details?.value.orEmpty()
        val sims = snapshot.sims.map { sim ->
            val primary = sim.primary
            // Cells without a network (most neighbours) take the serving cell's.
            val network = primary?.let { FileCellIndex.networkOf(it.mcc, it.mnc) }
            val servedFile = primary?.let { files.resolve(it, network, place) }
            // Without a fix, neighbours are measured from the serving site.
            val servedSite = servedFile?.site?.let { LatLon(it.lat, it.lon) }
            val reference = place ?: servedSite
            // Its carriers are looked for around the serving site only if that is no guess by channel and code.
            val carriersNear = servedSite.takeIf { servedFile?.exact == true }
            fun named(cell: RadioCell, file: FileMatch?): ResolvedCell =
                ResolvedCell(cell, Azimuth.of(file, network, details), file)
            ResolvedSim(
                sim = sim,
                operator = primary?.operator,
                primary = primary?.let { named(it, servedFile) },
                secondary = sim.secondary.map { named(it, files.resolveCarrier(it, network, reference, carriersNear)) },
                neighbours = sim.neighbours.map { named(it, files.resolve(it, network, reference)) },
            )
        }
        return ModemState(waiting = false, source = snapshot.source, takenAt = snapshot.takenAt, sims = sims, location = place)
    }

    /**
     * Phone location while collected; null until a fix. Source per Settings.modemGps (the last place stays across a
     * switch); with Settings.locationAlways off, only while a map is shown (MapPresence).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun places(): Flow<LatLon?> =
        combine(settings.locationAlways.state, MapPresence.count) { always, maps -> always || maps > 0 }
            .distinctUntilChanged()
            .flatMapLatest { asked -> if (asked) settings.modemGps.state.flatMapLatest { source -> phonePlace.fixes(source, FIX_EVERY_MS) } else kotlinx.coroutines.flow.emptyFlow() }
            .map<Location, LatLon?> { LatLon(it.latitude, it.longitude, if (it.hasAccuracy()) it.accuracy else null) }
            .onStart { emit(null) }

    private class Collecting(val session: ModemSession, from: Long) {
        val cells = CellCollector(session, from)
        val sights = SightCollector(session, cells)
        val details = DetailCollector(session, cells)
    }

    private var collector: Collecting? = null

    /** Keeps what the person's files lack of the cells the phone is on, if it is asked for ([CellFiles.collecting]). */
    private fun collect(reading: Reading) {
        val files = cellFiles?.takeIf { it.collects }
        val session = live.value
        if (files == null || session == null || reading !is Reading.Cells) {
            if (files == null) collector = null
            return
        }
        val at = reading.snapshot.takenAt
        val now = collector?.takeIf { it.session === session } ?: Collecting(session, at).also { collector = it }
        for (cell in now.cells.upTo(at)) files.met(cell, at, gnbBits(cell))
        for (seen in now.sights.upTo(at, reading.snapshot.source.taStepM(settings.modemTaStep.value))) files.saw(seen.cell, seen.sights)
        for (told in now.details.upTo(at)) files.told(told, at)
    }

    /** How long the gNB ids of [cell]'s network are: as chosen, else as learned. */
    fun gnbBits(cell: RadioCell): Int =
        settings.gnbLength.all.value.takeIf { it != Settings.GNB_LENGTH_AUTO } ?: GnbLengths.bits(cell.mcc, cell.mnc, gnbLengths.state.value)

    /** Passes the serving cells to the spoofing check ([SpoofGuard]). */
    private fun tellPlace(state: ModemState) {
        // A new place re-emits an old reading; skip it once stale.
        if (System.currentTimeMillis() - state.takenAt > HEARD_MS) return
        val served = state.sims.mapNotNull { it.primary }
        // A satellite's cell spans countries: where it was first heard says nothing of the place.
        val onGround = served.filterNot { Satellite.cellIs(it.cell) }
        val taStepM = state.source.taStepM(settings.modemTaStep.value)
        phonePlace.heard(
            onGround.mapNotNull { it.cell.mcc }.toSet(),
            onGround.mapNotNull { it.cell.run { SpoofGuard.cellKey(mcc, mnc, tac, cellId, wide = rat == Rat.LTE || rat == Rat.NR) } }.toSet(),
            onGround.mapNotNull { serving ->
                // A place worked out from the phone's own fixes is no witness against them.
                serving.file?.takeIf { it.exact && !it.ambiguous && !it.site.approximate }?.let { Station.of("${it.fileId}:${it.siteIndex}", it.site.lat, it.site.lon, serving.cell, taStepM = taStepM) }
            },
        )
    }

    private companion object {
        /** The app, closed from the recent apps, waits this long for the logger's stop to be on its way. */
        const val LEAVE_MS = 1_200L

        /** How long no-root Forcing waits for a reading newer than its lock. */
        const val FRESH_CELLS_MS = 4_000L

        /** Between Android's readings without root, unless the modem sends its cells by itself ([cellPush]). */
        const val ANDROID_MS = 1_500L

        /** Android's readings stand in this long before root is retried after a lost or busy helper. */
        const val ROOT_RETRY_MS = 30_000L

        /** How long a modem told to restart is down at most, where nothing says that it is up: 8 s on an Exynos 5400. */
        const val MODEM_DOWN_MS = 10_000L

        /** A root action of another modem family. */
        const val NOT_ON_THIS_MODEM = "not available on this modem"

        /**
         * [simBack]: the longest wait for the SIM, and the time its system gets to set its network types (MIUI on an X52
         * phone does as the SIM loads, some 10 s after the restart).
         */
        const val SIM_BACK_MS = 30_000L
        const val SIM_TYPES_MS = 3_000L

        /**
         * [searchOlder]: the longest wait for the first channel of the other technology, then for its neighbours: until
         * none is new for [SEARCH_QUIET_MS] (an X52 names six within 4 to 12 s).
         */
        const val SEARCH_ARRIVE_MS = 20_000L
        const val SEARCH_LISTEN_MS = 15_000L
        const val SEARCH_QUIET_MS = 6_000L
        const val SEARCH_STEP_MS = 250L
        const val SEARCH_UNDO_TRIES = 5
        const val SEARCH_UNDO_GAP_MS = 6_000L

        /** Reads, and the gap between them, when checking that the modem follows Android ([typesByAndroid]). */
        const val FOLLOW_READS = 21
        const val FOLLOW_GAP_MS = 100L

        /** Tries, and the gap between them, to read the file of the whole-channel LTE lock ([lteChannels]). */
        const val CHANNEL_READS = 4
        const val CHANNEL_READ_MS = 150L

        /** A reading this old says nothing of the cells the phone is on now. */
        const val HEARD_MS = 30_000L

        /** Location request interval: the receivers' own rate. */
        const val FIX_EVERY_MS = 1_000L

        /** A new log starts with the last fix only this fresh (the map's reach for a reading's place). */
        const val PLACE_FRESH_MS = 60_000L

        /** The place in [state] moves only past this; fixes come every second. */
        const val PLACE_STEP_M = 5.0

        /** A pause this long starts a new log. */
        const val IDLE_SPLIT_MS = 30 * 60_000L

        /** How often [noteDataSim] checks the data SIM: the most a change can lag in the log. */
        const val DATA_CHECK_MS = 2_000L

        /** Gap between IMS voice checks; the registration changes only on a move between Wi-Fi, LTE and NR. */
        const val IMS_CHECK_MS = 1_000L

        /** Gap between checks of what Android says of the networks ([noteNetworks]). */
        const val NETWORK_CHECK_MS = 2_000L

        /** Gap between checks of the data connections ([noteLinks]); and how long the registry may take to answer. */
        const val LINKS_CHECK_MS = 2_000L
        const val REGISTRY_WAIT_MS = 5_000L

        /** Shortest log a heap split ([heapShort]) applies to; and how often the heap is checked. */
        const val SHORTEST_SPLIT_MS = 3_600_000L
        const val HEAP_CHECK_MS = 60_000L

        /** A log updated this recently is being read, so its helper is up. */
        const val SAMPLE_WHILE_READ_MS = 15_000L
    }
}
