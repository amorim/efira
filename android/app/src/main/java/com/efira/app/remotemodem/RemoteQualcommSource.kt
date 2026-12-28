package com.efira.app.remotemodem

import android.content.Context
import com.efira.app.modem.LteCellId
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.DiagRecord
import com.efira.app.modem.qc.ComboDrain
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.HeardCell
import com.efira.app.modem.qc.HelperLink
import com.efira.app.modem.qc.IphoneTrace
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Stream
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.QualcommSource
import com.efira.app.modem.qc.RawStream
import com.efira.app.modem.qc.SignallingDrain
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.speedtest.LocalNetwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import org.json.JSONObject
import java.io.IOException

/**
 * Remote Qualcomm source over TCP, talking to `efira-diagd -tcp <port>` running on a rooted Qualcomm hotspot, router,
 * or phone.
 *
 * When the remote helper advertises embedded QMI support (`"qmi":true` in its handshake), this drives a full
 * [QualcommSource] over two TCP links (QMI + DIAG) to the same port — providing full Live Data, Map, Info (DMS, SIM,
 * IMS, CA, MBN, EFS, NV), and Forcing (RAT/band/cell/PLMN locks, scans).
 *
 * On DIAG-only helpers without QMI (`"qmi":false`), it falls back to DIAG-only telemetry (`stats`, `l3`, `combos`,
 * `0xB0C2`) while still exposing EFS/NV/DIAG commands through [activeSource].
 */
class RemoteQualcommSource internal constructor(
    private val context: Context? = null,
    private val rawDiag: () -> Int = { 0 },
    private val decoder: () -> MessageDecoder? = { null },
    private val linkFactory: (String, Int) -> HelperLink = { host, port -> TcpHelperLink(host, port) },
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        context: Context,
        rawDiag: () -> Int = { 0 },
        decoder: () -> MessageDecoder? = { null },
    ) : this(context, rawDiag, decoder, { host, port -> TcpHelperLink(host, port, context = context) })

    private val statusState = MutableStateFlow(RemoteModemStatus())

    /** Live TCP connection and helper status for Settings and the header switcher. */
    val status: StateFlow<RemoteModemStatus> get() = statusState

    /** Active remote [QualcommSource] for Info, Forcing, EFS, NV, MBN, and scans; null when disconnected. */
    @Volatile
    var activeSource: QualcommSource? = null
        private set

    /** True when the active remote helper supports QMI in addition to DIAG. */
    @Volatile
    var hasQmi: Boolean = false
        private set

    /** Signalling and RACH logs (wired to ModemMonitor's signal sink). */
    @Volatile
    var onLogs: ((List<QcLogRaw>) -> Unit)? = null
        set(value) {
            field = value
            activeSource?.onLogs = value
        }

    /** Optional raw DIAG stream chunks (wired to ModemMonitor's raw DIAG sink). */
    @Volatile
    var onDiag: ((DiagRecord) -> Unit)? = null
        set(value) {
            field = value
            activeSource?.onDiag = value
        }

    @Volatile
    private var activeDiagLink: HelperLink? = null

    @Volatile
    private var activeQmiLink: HelperLink? = null

    // Per-session DIAG-only fallback state
    private var signallingSince = 0L
    private var combos: ComboDrain? = null
    private var rawStream = RawStream(DiagRecord.QUALCOMM)
    private var lastB0c2Seen = -1L
    private var roundsSinceB0c2 = 0
    private var checkSim2 = false
    private val mibBySim = HashMap<Int, ByteArray>()
    private val lteNamed = HashMap<LteCellId, IphoneTrace.Named>()
    private val nrNamed = HashMap<IphoneTrace.NrCellId, IphoneTrace.Named>()
    private val nrStream = L3Stream()

    // Rate measurement
    private var rateAtMono = 0L
    private var rateBytes = 0L
    private var lastRateBps = 0L

    fun readings(host: String, port: Int, intervalMs: () -> Long = { 1_000L }): Flow<Reading> = flow {
        val endpoint = "$host:$port"
        resetAll()
        ModemJournal.add("Remote Qualcomm: connecting to $endpoint")
        var backoffMs = RECONNECT_MIN_MS
        try {
            while (currentCoroutineContext().isActive) {
                val diagLink = linkFactory(host, port)
                val qmiLink = linkFactory(host, port)
                activeDiagLink = diagLink
                activeQmiLink = qmiLink
                resetLinkState(diagLink)
                statusState.value = RemoteModemStatus(
                    active = true,
                    connecting = true,
                    connected = false,
                    endpoint = endpoint,
                )
                val ctx = context
                val qc = ctx?.let {
                    QualcommSource(
                        context = it,
                        rawDiag = rawDiag,
                        qmiLink = qmiLink,
                        diagLink = diagLink,
                        remote = true,
                    ).also { src ->
                        src.onLogs = onLogs
                        src.onDiag = onDiag
                    }
                }
                activeSource = qc
                try {
                    diagLink.ensure()
                    backoffMs = RECONNECT_MIN_MS
                    val tcpDiag = diagLink as? TcpHelperLink
                    val tcpQmi = qmiLink as? TcpHelperLink
                    val version = tcpDiag?.remoteVersion.orEmpty()
                    val qmiSupported = tcpDiag?.remoteHasQmi == true && qc != null
                    hasQmi = qmiSupported
                    val modeTag = if (qmiSupported) "QMI+DIAG" else "DIAG"
                    ModemJournal.add(
                        "Remote Qualcomm: connected to $endpoint ($modeTag" +
                            (if (version.isNotEmpty()) " · $version" else "") + ")",
                    )
                    statusState.value = RemoteModemStatus(
                        active = true,
                        connecting = false,
                        connected = true,
                        endpoint = endpoint,
                        detail = listOf(modeTag, version).filter { it.isNotEmpty() }.joinToString(" · "),
                        hostName = tcpDiag?.remoteHost.orEmpty(),
                        kernel = tcpDiag?.remoteKernel.orEmpty(),
                        hardware = tcpDiag?.remoteHardware.orEmpty(),
                    )
                    rateAtMono = monoMs()
                    rateBytes = (tcpDiag?.bytesReceived ?: 0L) + (tcpQmi?.bytesReceived ?: 0L)
                    lastRateBps = 0L

                    if (qmiSupported && qc != null) {
                        var rounds = 0L
                        qc.readings(intervalMs).collect { reading ->
                            rounds++
                            updateQmiStatus(tcpDiag, tcpQmi, endpoint, version, rounds)
                            emit(reading)
                        }
                    } else {
                        runCatching { qmiLink.close() }
                        while (currentCoroutineContext().isActive) {
                            val started = monoMs()
                            val reading = pollRound(diagLink, endpoint)
                            emit(reading)
                            val wait = (intervalMs() - (monoMs() - started)).coerceAtLeast(MIN_GAP_MS)
                            delay(wait)
                        }
                    }
                } catch (error: Exception) {
                    if (!currentCoroutineContext().isActive) break
                    val localBlocked = LocalNetwork.blocked(error)
                    val message = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                    statusState.value = RemoteModemStatus(
                        active = true,
                        connecting = false,
                        connected = false,
                        endpoint = endpoint,
                        error = message,
                    )
                    emit(emptyReading(wallMs()))
                    runCatching { diagLink.close() }
                    runCatching { qmiLink.close() }
                    delay(if (localBlocked) RECONNECT_MIN_MS else backoffMs)
                    backoffMs = if (localBlocked) RECONNECT_MIN_MS else (backoffMs * 2).coerceAtMost(RECONNECT_MAX_MS)
                } finally {
                    runCatching { diagLink.close() }
                    runCatching { qmiLink.close() }
                    if (activeDiagLink === diagLink) activeDiagLink = null
                    if (activeQmiLink === qmiLink) activeQmiLink = null
                    if (activeSource === qc) activeSource = null
                    hasQmi = false
                }
            }
        } finally {
            activeDiagLink?.let { runCatching { it.close() } }
            activeQmiLink?.let { runCatching { it.close() } }
            activeDiagLink = null
            activeQmiLink = null
            activeSource = null
            hasQmi = false
            statusState.value = RemoteModemStatus()
        }
    }.flowOn(Dispatchers.IO)

    /** Snapshot of the remote helper's `raws` for the debug archive; null when disconnected. */
    fun raws(): String? = activeSource?.diagRaws() ?: activeDiagLink?.let { link ->
        runCatching { link.request(JSONObject().put("cmd", "raws")).toString() }.getOrNull()
    }

    fun shutdown() {
        val d = activeDiagLink
        val q = activeQmiLink
        activeDiagLink = null
        activeQmiLink = null
        activeSource = null
        hasQmi = false
        if (d != null || q != null) {
            Thread {
                runCatching { d?.close() }
                runCatching { q?.close() }
            }.start()
        }
        statusState.value = RemoteModemStatus()
    }

    private fun updateQmiStatus(
        tcpDiag: TcpHelperLink?,
        tcpQmi: TcpHelperLink?,
        endpoint: String,
        version: String,
        rounds: Long,
    ) {
        val nowMono = monoMs()
        val dt = nowMono - rateAtMono
        if (dt >= RATE_WINDOW_MS) {
            val nowBytes = (tcpDiag?.bytesReceived ?: 0L) + (tcpQmi?.bytesReceived ?: 0L)
            lastRateBps = ((nowBytes - rateBytes).coerceAtLeast(0L) * 1000L) / dt
            rateAtMono = nowMono
            rateBytes = nowBytes
        }
        val detail = listOf("QMI+DIAG", version).filter { it.isNotEmpty() }.joinToString(" · ")
        statusState.value = RemoteModemStatus(
            active = true,
            connecting = false,
            connected = true,
            endpoint = endpoint,
            detail = detail,
            rateBps = lastRateBps,
            count = rounds,
            countLabel = "polls",
            error = "",
            hostName = tcpDiag?.remoteHost.orEmpty(),
            kernel = tcpDiag?.remoteKernel.orEmpty(),
            hardware = tcpDiag?.remoteHardware.orEmpty(),
        )
    }

    private fun resetAll() {
        mibBySim.clear()
        lteNamed.clear()
        nrNamed.clear()
        checkSim2 = false
        lastB0c2Seen = -1L
        roundsSinceB0c2 = 0
        lastRateBps = 0L
    }

    private fun resetLinkState(link: HelperLink) {
        signallingSince = 0L
        combos = ComboDrain { since -> link.request(JSONObject().put("cmd", "combos").put("since", since)) }
        rawStream = RawStream(DiagRecord.QUALCOMM)
        lastB0c2Seen = -1L
        roundsSinceB0c2 = 0
    }

    internal fun pollRound(link: HelperLink, endpoint: String): Reading.Cells {
        val now = wallMs()
        val figures = ArrayList<String?>(2)

        val sim1Reply = link.request(JSONObject().put("cmd", "stats").put("sim", 1))
        if (!sim1Reply.optBoolean("ok", true)) {
            throw IOException(sim1Reply.optString("error", "stats failed"))
        }
        figures += sim1Reply.toString()

        if (!checkSim2) {
            val mdLogs = sim1Reply.optJSONArray("md_logs")
            val sim2MdLogs = mdLogs?.optLong(2, 0L) ?: 0L
            if (sim1Reply.optBoolean("sim_tags") || sim1Reply.optLong("dsds_logs") > 0L || sim2MdLogs > 0L) {
                checkSim2 = true
            }
        }
        if (checkSim2) {
            val sim2Reply = runCatching { link.request(JSONObject().put("cmd", "stats").put("sim", 2)) }.getOrNull()
            figures += sim2Reply?.takeIf { it.optBoolean("ok", true) }?.toString()
        }

        val drained = drainSignalling(link, now)

        if (roundsSinceB0c2 == 0 || roundsSinceB0c2 >= B0C2_POLL_ROUNDS || drained) {
            roundsSinceB0c2 = 1
            runCatching { pollServingCellInfo(link) }
        } else {
            roundsSinceB0c2++
        }

        val level = rawDiag()
        if (level > 0 || onDiag != null) {
            runCatching { rawStream.pull(link, level > 0, all = level >= 2, sink = onDiag) }
        }

        updateStatus(link, endpoint, sim1Reply)
        return buildReading(now, figures)
    }

    private fun drainSignalling(link: HelperLink, now: Long): Boolean {
        val drained = SignallingDrain.drain(signallingSince) { since ->
            link.request(JSONObject().put("cmd", "l3").put("since", since))
        }
        var any = false
        if (drained != null) {
            signallingSince = drained.last
            if (drained.overwritten > 0) {
                ModemJournal.add("Remote Qualcomm signalling: ${drained.overwritten} logs overwritten before read")
            }
            if (drained.logs.isNotEmpty()) {
                any = true
                for (log in drained.logs) learnFromLog(log)
                onLogs?.invoke(drained.logs)
            }
        }
        val comboLogs = combos?.drain(now).orEmpty()
        if (comboLogs.isNotEmpty()) {
            any = true
            onLogs?.invoke(comboLogs)
        }
        return any
    }

    private fun pollServingCellInfo(link: HelperLink) {
        val reply = link.request(JSONObject().put("cmd", "raw").put("code", "B0C2"))
        if (!reply.optBoolean("ok")) return
        val seen = reply.optLong("seen", 0L)
        if (seen <= 0L || seen == lastB0c2Seen) return
        lastB0c2Seen = seen
        val logs = reply.optJSONArray("logs") ?: return
        for (i in 0 until logs.length()) {
            val hex = logs.optJSONObject(i)?.optString("hex")?.takeIf { it.isNotEmpty() } ?: continue
            val payload = runCatching { hexToBytes(hex) }.getOrNull() ?: continue
            val (cellId, named) = IphoneTrace.servingCellInfo(payload) ?: continue
            mergeLteNamed(cellId, named, preferNew = true)
        }
    }

    private fun learnFromLog(log: QcLogRaw) {
        when (log.code) {
            L3.LTE_MIB_LOG -> mibBySim[log.sim] = log.payload
            L3.LTE_RRC -> {
                val heard = runCatching { HeardCell.of(log.payload, mibBySim[log.sim]) }.getOrNull() ?: return
                mergeLteNamed(
                    LteCellId(heard.earfcn.toLong(), heard.pci),
                    IphoneTrace.Named(heard.cellId, heard.tac, heard.network, heard.bandwidthMhz),
                    preferNew = false,
                )
            }
            L3.NR_RRC -> {
                val dec = decoder() ?: return
                val (id, named) = IphoneTrace.nrSib1(log, nrStream, dec) ?: return
                val existing = nrNamed[id]
                nrNamed[id] = if (existing == null) named else IphoneTrace.Named(
                    cellId = named.cellId ?: existing.cellId,
                    tac = named.tac ?: existing.tac,
                    network = named.network ?: existing.network,
                    bandwidthMhz = named.bandwidthMhz ?: existing.bandwidthMhz,
                )
            }
        }
    }

    private fun mergeLteNamed(id: LteCellId, incoming: IphoneTrace.Named, preferNew: Boolean) {
        val prev = lteNamed[id]
        lteNamed[id] = when {
            prev == null -> incoming
            preferNew -> IphoneTrace.Named(
                cellId = incoming.cellId ?: prev.cellId,
                tac = incoming.tac ?: prev.tac,
                network = incoming.network ?: prev.network,
                bandwidthMhz = incoming.bandwidthMhz ?: prev.bandwidthMhz,
            )
            else -> IphoneTrace.Named(
                cellId = prev.cellId ?: incoming.cellId,
                tac = prev.tac ?: incoming.tac,
                network = prev.network ?: incoming.network,
                bandwidthMhz = prev.bandwidthMhz ?: incoming.bandwidthMhz,
            )
        }
    }

    private fun buildReading(now: Long, figures: List<String?>): Reading.Cells {
        val statsMap = HashMap<Int, String>()
        val sims = ArrayList<SimRadio>()
        for ((slot, rawJson) in figures.withIndex()) {
            val json = rawJson ?: continue
            val served = IphoneTrace.withWidths(IphoneTrace.served(json), lteNamed)
            val parsed = runCatching { DiagStats.parse(JSONObject(served)) }.getOrNull() ?: continue
            val sim = IphoneTrace.sim(slot, parsed, lteNamed, nrNamed) ?: continue
            sims += sim
            statsMap[slot] = served
        }
        return Reading.Cells(
            snapshot = RadioSnapshot(SourceKind.QUALCOMM, now, sims),
            stats = statsMap,
        )
    }

    private fun updateStatus(link: HelperLink, endpoint: String, statsReply: JSONObject) {
        val tcpLink = link as? TcpHelperLink
        if (tcpLink != null) {
            val nowMono = monoMs()
            val dt = nowMono - rateAtMono
            if (dt >= RATE_WINDOW_MS) {
                val nowBytes = tcpLink.bytesReceived
                lastRateBps = ((nowBytes - rateBytes).coerceAtLeast(0L) * 1000L) / dt
                rateAtMono = nowMono
                rateBytes = nowBytes
            }
        }
        val version = statsReply.optString("version").ifEmpty { tcpLink?.remoteVersion.orEmpty() }
        val dev = statsReply.optString("md_dev").ifEmpty { statsReply.optString("route") }
        val noLogs = statsReply.optString("no_logs")
        val mdState = statsReply.optString("md")
        val logs = statsReply.optLong("logs", 0L)
        val detail = listOf(version, dev).filter { it.isNotEmpty() }.joinToString(" · ")
        val warning = when {
            noLogs.isNotEmpty() -> noLogs
            mdState.startsWith("off:") || mdState.startsWith("busy:") -> mdState
            else -> ""
        }
        statusState.value = RemoteModemStatus(
            active = true,
            connecting = false,
            connected = true,
            endpoint = endpoint,
            detail = if (warning.isNotEmpty()) "$detail ($warning)" else detail,
            rateBps = lastRateBps,
            count = logs,
            countLabel = "logs",
            error = "",
            hostName = tcpLink?.remoteHost.orEmpty(),
            kernel = tcpLink?.remoteKernel.orEmpty(),
            hardware = tcpLink?.remoteHardware.orEmpty(),
        )
    }

    private fun emptyReading(now: Long) = Reading.Cells(RadioSnapshot(SourceKind.QUALCOMM, now, emptyList()))

    companion object {
        private const val MIN_GAP_MS = 250L
        private const val RECONNECT_MIN_MS = 1_000L
        private const val RECONNECT_MAX_MS = 5_000L
        private const val RATE_WINDOW_MS = 1_000L
        private const val B0C2_POLL_ROUNDS = 5
    }
}
