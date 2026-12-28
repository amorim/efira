package com.efira.app.remotemodem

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
import com.efira.app.modem.qc.RawStream
import com.efira.app.modem.qc.SignallingDrain
import com.efira.app.modem.qc.hexToBytes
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
 * Remote Qualcomm diagnostic source over TCP, talking to `efira-diagd -tcp <port>` running on a rooted Qualcomm
 * hotspot, router, or phone.
 *
 * Because `efira-diagd` decodes physical-layer DIAG logs on the remote device and only sends compact JSON summaries
 * (plus on-demand L3 signalling, combos, and optional raw DIAG), wireless bandwidth stays around a few KB/s.
 *
 * Cell identities (PLMN, TAC, Cell ID, bandwidth) are learned directly from the remote modem's DIAG logs:
 * `0xB0C2` (LTE RRC Serving Cell Info), `0xB0C0` + `0xB0C1` (LTE SIB1 + MIB), and `0xB821` (NR SIB1). The phone's
 * own cellular telephony is never mixed in.
 */
class RemoteQualcommSource internal constructor(
    private val rawDiag: () -> Int = { 0 },
    private val decoder: () -> MessageDecoder? = { null },
    private val linkFactory: (String, Int) -> HelperLink = { host, port -> TcpHelperLink(host, port) },
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        rawDiag: () -> Int = { 0 },
        decoder: () -> MessageDecoder? = { null },
    ) : this(rawDiag, decoder, { host, port -> TcpHelperLink(host, port) })
    private val statusState = MutableStateFlow(RemoteModemStatus())

    /** Live TCP connection and helper status for Settings and the header indicator. */
    val status: StateFlow<RemoteModemStatus> get() = statusState

    /** Signalling and RACH logs (wired to ModemMonitor's signal sink). */
    @Volatile
    var onLogs: ((List<QcLogRaw>) -> Unit)? = null

    /** Optional raw DIAG stream chunks (wired to ModemMonitor's raw DIAG sink). */
    @Volatile
    var onDiag: ((DiagRecord) -> Unit)? = null

    @Volatile
    private var activeLink: HelperLink? = null

    // Per-session state reset on each readings() start or reconnect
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
                val link = linkFactory(host, port)
                activeLink = link
                resetLinkState(link)
                statusState.value = RemoteModemStatus(
                    active = true,
                    connecting = true,
                    connected = false,
                    endpoint = endpoint,
                )
                try {
                    link.ensure()
                    backoffMs = RECONNECT_MIN_MS
                    val version = (link as? TcpHelperLink)?.remoteVersion.orEmpty()
                    ModemJournal.add("Remote Qualcomm: connected to $endpoint" + if (version.isNotEmpty()) " ($version)" else "")
                    statusState.value = RemoteModemStatus(
                        active = true,
                        connecting = false,
                        connected = true,
                        endpoint = endpoint,
                        detail = version,
                    )
                    rateAtMono = monoMs()
                    rateBytes = (link as? TcpHelperLink)?.bytesReceived ?: 0L
                    lastRateBps = 0L

                    while (currentCoroutineContext().isActive) {
                        val started = monoMs()
                        val reading = pollRound(link, endpoint)
                        emit(reading)
                        val wait = (intervalMs() - (monoMs() - started)).coerceAtLeast(MIN_GAP_MS)
                        delay(wait)
                    }
                } catch (error: Exception) {
                    if (!currentCoroutineContext().isActive) break
                    val message = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                    statusState.value = RemoteModemStatus(
                        active = true,
                        connecting = false,
                        connected = false,
                        endpoint = endpoint,
                        error = message,
                    )
                    emit(emptyReading(wallMs()))
                    runCatching { link.close() }
                    if (activeLink === link) activeLink = null
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(RECONNECT_MAX_MS)
                } finally {
                    runCatching { link.close() }
                    if (activeLink === link) activeLink = null
                }
            }
        } finally {
            activeLink?.let { runCatching { it.close() } }
            activeLink = null
            statusState.value = RemoteModemStatus()
        }
    }.flowOn(Dispatchers.IO)

    /** Snapshot of the remote helper's `raws` for the debug archive; null when disconnected. */
    fun raws(): String? = activeLink?.let { link ->
        runCatching { link.request(JSONObject().put("cmd", "raws")).toString() }.getOrNull()
    }

    fun shutdown() {
        val link = activeLink
        activeLink = null
        if (link != null) {
            Thread { runCatching { link.close() } }.start()
        }
        statusState.value = RemoteModemStatus()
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

        // Detect dual-SIM activity on the remote modem so single-SIM hotspots avoid a second stats RPC.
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

        // Drain L3 signalling, combos, and optional raw DIAG stream.
        val drained = drainSignalling(link, now)

        // Periodically pull 0xB0C2 (LTE RRC Serving Cell Info) to learn Cell ID, TAC, PLMN, and bandwidth.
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
