package com.efira.app.remotemtk

import android.content.Context
import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.log.DiagRecord
import com.efira.app.modem.mtk.MediatekSource
import com.efira.app.modem.mtk.MtkAccess
import com.efira.app.modem.mtk.MtkCall
import com.efira.app.modem.mtk.MtkCdma
import com.efira.app.modem.mtk.MtkDebug
import com.efira.app.modem.mtk.MtkEmFallback
import com.efira.app.modem.mtk.MtkGsm
import com.efira.app.modem.mtk.MtkIcdLayouts
import com.efira.app.modem.mtk.MtkLayout
import com.efira.app.modem.mtk.MtkLte
import com.efira.app.modem.mtk.MtkNr
import com.efira.app.modem.mtk.MtkPlaces
import com.efira.app.modem.mtk.MtkRach
import com.efira.app.modem.mtk.MtkSignal
import com.efira.app.modem.mtk.MtkStacks
import com.efira.app.modem.mtk.MtkWcdma
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.QcLogRaw
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import org.json.JSONObject

/**
 * Remote MediaTek diagnostic source over TCP (e.g. a MediaTek 5G CPE / router running `emdlogger1` in WiFi/TCP mode).
 *
 * Reuses Efira's built-in MediaTek ICD, EM, RACH, and OTA signalling decoders without needing root on the Android
 * device or a custom daemon on the router. Feeds a synthetic single-SIM snapshot into [MediatekSource.withRecords]
 * so the phone's own cellular modem does not interfere with the remote modem's telemetry.
 */
class RemoteMediatekSource(
    context: Context? = null,
    private val rawDiag: () -> Int = { 0 },
) {
    private val client = RemoteMtkClient(context = context, rawDiagLevel = rawDiag)

    /** Live TCP connection and frame parser status for the Settings UI. */
    val status: StateFlow<RemoteMtkStatus> get() = client.status

    /** Signalling and RACH logs (wired to ModemMonitor's signal sink). */
    @Volatile
    var onLogs: ((List<QcLogRaw>) -> Unit)? = null

    /** Optional raw DIAG stream chunks (wired to ModemMonitor's raw DIAG sink). */
    @Volatile
    var onDiag: ((DiagRecord) -> Unit)? = null

    // Per-session state (reset on each readings() collection)
    private var readingSince = 0L
    private var otaSince = 0L
    private var eventsSince = 0L
    private var rachNumber = 1L shl 41
    private var plainNasSeen = false
    private var nrPagingTraced = false
    private var wholeSip = false
    private var lastPrimary: RadioCell? = null

    private val familyModules = HashMap<String, HashSet<Int>>()
    private val lately = LinkedHashMap<Pair<Int, Int>, Long>()
    private val legEnded = HashMap<Int, Long>()
    private val agentAccesses = HashMap<Int, MtkAccess>()
    private val heard = HashMap<Int, MtkNr.Heard>()
    private val stacks = MtkStacks()
    private val places = MtkPlaces(stacks)
    private val selections = HashMap<Int, MtkGsm.Selected>()
    private val calls = HashMap<Int, MtkCall>()
    private val ims = HashMap<Int, MtkDebug.Ims>()
    private val measurings = HashMap<Int, MtkNr.Measurings>()
    private val identities = HashMap<Int, Pair<Long, MtkLte.Identity>>()
    private val nrAdvance = HashMap<Int, Pair<Int?, Int>>()
    private val timingAdvance = HashMap<Int, Triple<Int, Int, Int>>()
    private val lastAnswer = HashMap<Int, Int>()

    private val stacksFromZero: Boolean get() = stacks.recordsFromZero

    fun readings(endpoint: String, intervalMs: () -> Long = { 1_000L }): Flow<Reading> = flow {
        resetState()
        readingSince = System.currentTimeMillis()
        ModemJournal.add("Remote MediaTek: connecting to $endpoint")
        client.start(endpoint)
        try {
            while (currentCoroutineContext().isActive) {
                val reading = runCatching { pollRound() }.getOrElse { emptyReading(System.currentTimeMillis()) }
                emit(reading)
                delay(intervalMs().coerceAtLeast(250L))
            }
        } finally {
            client.stop()
        }
    }.flowOn(Dispatchers.IO)

    fun shutdown() {
        Thread { runCatching { client.stop() } }.start()
    }

    private fun resetState() {
        otaSince = 0L
        eventsSince = 0L
        plainNasSeen = false
        nrPagingTraced = false
        wholeSip = false
        lastPrimary = null
        familyModules.clear()
        lately.clear()
        legEnded.clear()
        agentAccesses.clear()
        heard.clear()
        selections.clear()
        calls.clear()
        ims.clear()
        measurings.clear()
        identities.clear()
        nrAdvance.clear()
        timingAdvance.clear()
        lastAnswer.clear()
    }

    private fun pollRound(): Reading.Cells {
        val now = System.currentTimeMillis()
        if (rawDiag() > 0) {
            client.parser.drainRawDiag()?.let { bytes ->
                onDiag?.invoke(DiagRecord(now, DiagRecord.MEDIATEK, bytes))
            }
        }
        runCatching { pollSignalling(now) }
        runCatching { pollEvents(now) }

        val stored = client.parser.pullRecords(RECORD_CODES, EM_RECORD_SET)
        if (stored.isEmpty()) return emptyReading(now)

        val legacy = HashMap<Int, HashMap<String, Pair<MtkLayout.Message, ByteArray>>>()
        val selectedAt = HashMap<Int, Long>()

        if (stacks.first == null) {
            for (item in stored) {
                if (item.type == EM_RECORD) {
                    MtkEmFallback.resolveAgent(item.data)?.let { learn(it, item.data) }
                }
            }
        }

        val icdRecords = ArrayList<MtkNr.Record>(stored.size)
        for (item in stored) {
            val bytes = item.data
            if (item.type == EM_RECORD) {
                val resolved = MtkEmFallback.resolveAgent(bytes) ?: continue
                if (resolved.name == MtkCall.SPEECH) {
                    for (sim in engineeringSims(bytes)) call(sim).speech(resolved, bytes)
                    continue
                }
                if (resolved.name == MtkPlaces.MESSAGE) {
                    places.on(resolved, bytes, engineeringSims(bytes), MtkStacks.of(bytes))
                    continue
                }
                if (resolved.name !in MtkGsm.MESSAGES && resolved.name !in MtkWcdma.MESSAGES && resolved.name !in MtkCdma.MESSAGES) continue
                val fresh = when (resolved.name) {
                    MtkGsm.RADIO_LINK -> RADIO_LINK_FRESH_MS
                    MtkGsm.LAI, MtkGsm.CELL_SELECT -> Long.MAX_VALUE
                    in MtkWcdma.MESSAGES -> MtkWcdma.freshMs(resolved.name)
                    in MtkCdma.MESSAGES -> MtkCdma.freshMs(resolved.name)
                    else -> EM_FRESH_MS
                }
                if (item.ageMs <= fresh) {
                    for (sim in engineeringSims(bytes)) {
                        legacy.getOrPut(sim) { HashMap() }[resolved.name] = resolved to bytes
                        if (resolved.name == MtkGsm.CELL_SELECT) selectedAt[sim] = now - item.ageMs
                    }
                }
                continue
            }
            MtkNr.record(item.ageMs, bytes)?.let { icdRecords += it }
        }

        for ((sim, at) in selectedAt) {
            legacy[sim]?.let { selections.getOrPut(sim) { MtkGsm.Selected() }.check(it, at) }
        }
        for (record in icdRecords) stacks.measured(record.protocol, record.code)

        // Seed previous primary cell only when ICD records are present (keeps cell identity sticky across ticks
        // while still allowing seedLegacy() to activate when camped on 2G/3G/C2K).
        val seedCells = if (icdRecords.isNotEmpty()) listOfNotNull(lastPrimary) else emptyList()
        val base = Reading.Cells(
            RadioSnapshot(
                source = SourceKind.MEDIATEK,
                takenAt = now,
                sims = listOf(SimRadio(subscriptionId = 0, slot = 0, carrier = "", mode = NetworkMode.NONE, cells = seedCells)),
            ),
        )

        val withIcd = MediatekSource.withRecords(
            reading = base,
            records = icdRecords,
            nrAdvance = nrAdvance,
            lteAdvance = timingAdvance,
            heard = heard,
            stacksFromZero = stacksFromZero,
            ims = ims,
            calls = calls,
            now = now,
            measured = measurings,
            legEnded = legEnded,
            identities = identities,
        )
        val seeded = MediatekSource.seedLegacy(withIcd, legacy)
        val withLegacy = MediatekSource.withCdma(
            MediatekSource.withWcdma(
                MediatekSource.withGsm(seeded, legacy, calls, now),
                legacy,
                calls,
                now,
            ),
            legacy,
            calls,
            now,
        )
        val placed = withLegacy.copy(snapshot = withLegacy.snapshot.copy(sims = withLegacy.snapshot.sims.map(places::fill)))
        placed.snapshot.sims.firstOrNull()?.primary?.let { lastPrimary = it }
        return placed
    }

    private fun pollSignalling(now: Long) {
        val listener = onLogs ?: return
        val (last, entries) = client.parser.pullOta(otaSince)
        otaSince = last
        if (entries.isEmpty()) return
        lately.entries.removeAll { now - it.value > DUPLICATE_MS }
        val fresh = ArrayList<QcLogRaw>(entries.size)
        for (entry in entries) {
            if (entry.atMs < readingSince - BACKLOG_MS) continue
            val id = MtkSignal.channel(entry.channel, null) ?: continue
            if (entry.pdu.isEmpty()) continue
            val payload = MtkSignal.otaPayload(id, entry.before, entry.pdu)
            val told = MtkSignal.log(QcLogRaw(0, 0, 1, MtkSignal.OTA, payload)) ?: continue
            val sim = simOfFamily("OTA ${id / 100}", entry.module)
            if (told.layer == L3Layer.LTE_RRC && told.name in LEG_ENDS) {
                legEnded[sim] = maxOf(legEnded[sim] ?: 0L, entry.atMs)
            }
            if (told.layer == L3Layer.NR_RRC && told.channel == "PCCH") nrPagingTraced = true
            if (MtkSignal.plainNas(payload)) plainNasSeen = true
            if (plainNasSeen && MtkSignal.ciphered(payload)) continue
            if (MtkSignal.broadcast(payload)) {
                val key = MtkSignal.OTA to payload.contentHashCode()
                if (key in lately) continue
                lately[key] = now
            }
            fresh += QcLogRaw(entry.n, entry.atMs, sim, MtkSignal.OTA, payload)
        }
        if (fresh.isNotEmpty()) listener(fresh)
    }

    private fun pollEvents(now: Long) {
        val (last, entries) = client.parser.pullRecent(eventsSince, EVENT_CODES, EM_EVENT_SET)
        eventsSince = last
        val fresh = ArrayList<QcLogRaw>()
        for (entry in entries) {
            val bytes = entry.data
            if (bytes.firstOrNull()?.toInt() == EM_RECORD) {
                val sipMsg = MtkEmFallback.resolveAgent(bytes)?.takeIf { it.name == MtkSignal.SIP_MESSAGE } ?: continue
                val (number, payload) = MtkSignal.sipMessage(sipMsg, bytes) ?: continue
                wholeSip = true
                if (entry.atMs >= readingSince - BACKLOG_MS) {
                    fresh += QcLogRaw(entry.n, entry.atMs, number, MtkSignal.SIP, payload)
                }
                continue
            }
            val record = MtkNr.record(0, bytes) ?: continue
            val sim = if (MtkNr.slotOf(record.protocol, stacksFromZero) == 1) 2 else 1
            if (record.code in MtkNr.Heard.CODES) {
                val state = heard.getOrPut(sim) { MtkNr.Heard() }
                state.on(record.code, record.body, entry.atMs, record.timeMs)
                if (record.code == MtkIcdLayouts.NR_SCG_FAILURE) {
                    legEnded[sim] = maxOf(legEnded[sim] ?: 0L, entry.atMs)
                }
                continue
            }
            if (record.code in MtkCall.CODES) {
                call(sim).on(record.code, record.body, entry.atMs)
                if (entry.atMs >= readingSince - BACKLOG_MS) {
                    MtkCall.stateLog(record.code, record.body, entry.n, entry.atMs, sim)?.let { fresh += it }
                }
                continue
            }
            if (entry.atMs < readingSince - BACKLOG_MS) continue
            if (record.code == MtkIcdLayouts.NR_PAGING) {
                if (!nrPagingTraced) fresh += QcLogRaw(entry.n, entry.atMs, sim, MtkSignal.NR_PAGING, record.body)
                continue
            }
            if (record.code == MtkSignal.SIP_RECORD) {
                if (!wholeSip) MtkSignal.sipPayload(record.body)?.let { fresh += QcLogRaw(entry.n, entry.atMs, sim, MtkSignal.SIP, it) }
                continue
            }
            for ((code, json) in agentAccesses.getOrPut(sim) { MtkAccess() }.on(record.code, record.body)) {
                fresh += rachLog(sim, entry.atMs, code, json)
            }
        }
        if (fresh.isNotEmpty()) onLogs?.invoke(fresh)

        val counted = client.parser.countedRtp()
        for ((stack, streams) in counted) {
            call(if (MtkNr.slotOf(stack, stacksFromZero) == 1) 2 else 1).counted(streams, now)
        }
        for ((sim, call) in calls) {
            if (counted.none { (stack, _) -> (if (MtkNr.slotOf(stack, stacksFromZero) == 1) 2 else 1) == sim }) {
                call.counted(emptyList(), now)
            }
        }
    }

    private fun rachLog(sim: Int, at: Long, code: Int, json: JSONObject): QcLogRaw {
        if (code == MtkRach.CODE_MSG2 && json.has("ta")) lastAnswer[sim] = json.getInt("ta")
        if (code == MtkRach.CODE_NR_TRY && json.optInt("result", -1) == 0 && json.has("ta")) {
            nrAdvance[sim] = (if (json.has("pci")) json.getInt("pci") else null) to json.getInt("ta")
            heard[sim]?.resetMacTaDelta()
        }
        if (code == MtkRach.CODE_END && json.has("ta")) lastAnswer[sim] = json.getInt("ta")
        if (code == MtkRach.CODE_END && json.optInt("result", -1) == 0 && json.has("earfcn") && json.has("pci")) {
            lastAnswer[sim]?.let { timingAdvance[sim] = Triple(json.getInt("earfcn"), json.getInt("pci"), it) }
        }
        return QcLogRaw(rachNumber++, at, sim, code, json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun call(sim: Int): MtkCall =
        calls.getOrPut(sim) { MtkCall().also { it.note = { text -> ModemJournal.add("Remote MediaTek: $text", sim - 1) } } }

    private fun engineeringSims(record: ByteArray): List<Int> = stacks.sims(MtkStacks.of(record), stacksFromZero)

    private fun learn(message: MtkLayout.Message, record: ByteArray) {
        val registered = message.name == MtkPlaces.MESSAGE
        if (stacksFromZero || !stacks.heard(MtkStacks.of(record), registered, null)) return
        ims.remove(2)?.let { ims[1] = it }
        selections.remove(2)?.let { selections[1] = it }
    }

    private fun simOfFamily(family: String, module: Int): Int {
        val seen = familyModules.getOrPut(family) { HashSet() }
        seen += module
        return if (module - 1 in seen) 2 else 1
    }

    private fun emptyReading(now: Long): Reading.Cells = Reading.Cells(
        RadioSnapshot(
            source = SourceKind.MEDIATEK,
            takenAt = now,
            sims = listOf(SimRadio(subscriptionId = 0, slot = 0, carrier = "", mode = NetworkMode.NONE, cells = emptyList())),
        ),
    )

    private companion object {
        const val EM_RECORD = 0x13
        const val EM_FRESH_MS = 5_000L
        const val RADIO_LINK_FRESH_MS = 120_000L
        const val DUPLICATE_MS = 1_500L
        const val BACKLOG_MS = 30_000L

        val LEG_ENDS = setOf("RRC Connection Release", "SCG Failure Information NR")
        val RECORD_CODES: Set<Int> = (MtkNr.CODES + MtkLte.CODES).toSet()
        val EVENT_CODES: Set<Int> = (MtkAccess.CODES + MtkSignal.SIP_RECORD + MtkIcdLayouts.NR_PAGING + MtkNr.Heard.CODES + MtkCall.CODES).toSet()
        val EM_RECORD_SET: Set<Int> = MtkEmFallback.RECORD_EM_INFOS.toSet()
        val EM_EVENT_SET: Set<Int> = MtkEmFallback.EVENT_EM_INFOS.toSet()
    }
}
