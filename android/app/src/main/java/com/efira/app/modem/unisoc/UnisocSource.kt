package com.efira.app.modem.unisoc

import android.content.Context
import android.os.Build
import com.efira.app.modem.AndroidSource
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootFailure
import com.efira.app.modem.qc.RootHelper
import com.efira.app.modem.qc.RootShell
import com.efira.app.modem.shizuku.ShellReading
import com.efira.app.modem.shizuku.UnisocAtBridge
import com.efira.app.modem.shizuku.atLines
import com.efira.app.modem.shizuku.isAtVerdict
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONObject
import java.io.IOException

/** Live status reported by `efira-unisocd`. */
data class UnisocStatus(
    val mode: String,
    val at: String,
    val diag: String,
    val log: String,
    val firmware: String,
    val bytes: Long,
    val rate: Long,
    val ageMs: Long,
    val frames: Long,
    /** Why the helper could not start on its nodes. */
    val error: String,
    /** Why the log session could not start; empty while it runs or is not asked for. */
    val logError: String,
)

/**
 * UNISOC / Spreadtrum modem source with root. The phone is read as without root, with root's shell in Shizuku's place ([shell]):
 * the same registry, the same events and the same log of the modem, so that root never has less.
 *
 * The root helper (`modemd/efira-unisocd.c`) adds what only root reaches: the log straight from the modem's node
 * ([UnisocNodeLog]), with nothing written to storage, and an AT ring of its own, for Forcing ([bridge]) and, while there is no
 * log, for the engineering measurements of `AT+SPENGMD` (LTE serving cell and carriers, LTE neighbours, 5G NR serving cell,
 * GSM). It is given only the nodes the phone's vendor properties declare ([UnisocDevices]); a phone that declares none is not
 * UNISOC ([ruledOut]).
 */
class UnisocSource(
    private val context: Context,
    private val android: AndroidSource,
    rawDiag: () -> Int = { 0 },
    rateMs: () -> Long = { 1_000 },
) {
    private val helper = RootHelper(
        context,
        asset = if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) "modem/efira-unisocd-arm" else "modem/efira-unisocd",
        process = "efira-unisocd",
        socketName = "efira_unisoc",
        version = HELPER_VERSION,
        startupMs = 8_000,
        arguments = { devices?.arguments().orEmpty() },
        leaves = true,
    )

    /** The declared nodes, read once per process before the helper first starts ([ensureHelper]). */
    @Volatile
    private var devices: UnisocDevices? = null

    /** Why the phone is read without the helper in this run of [readings]; null while it is there. */
    @Volatile
    private var noHelper: String? = null

    @Volatile
    var status: UnisocStatus? = null
        private set

    /** The modem's figures come over the helper's AT ring. */
    val readsRing: Boolean get() = shell.running && status?.at?.isNotEmpty() == true

    /** Root's shell in the place of Shizuku's, with the modem's own log node. */
    val shell: ShellReading = ShellReading(context, rawDiag, rateMs, byRoot = true).also {
        it.node = UnisocNodeLog({ devices?.log }, ::requestBytes, { body -> request(body) })
    }

    /** AT lines over the helper's ring. It names no SIM: a ring is a session of the first SIM's. */
    internal val bridge = UnisocAtBridge { _, line ->
        val reply = request(JSONObject().put("cmd", "at").put("line", line))
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error").ifEmpty { "the modem did not answer $line" })
        val said = reply.optString("reply")
        // AT over DIAG may leave the final result to the frame's end.
        if (atLines(said, line).any(::isAtVerdict)) said else said + "\n" + reply.optString("final", "OK")
    }

    /** A cell mismatch between the modem's replies and Android was journaled in this run of [readings]. */
    @Volatile
    private var mismatchSaid = false

    fun readings(intervalMs: () -> Long = { 1_000 }): Flow<Reading> = flow {
        mismatchSaid = false
        noHelper = null
        try {
            ensureHelper()
        } catch (failure: RootFailure) {
            // Root works and the phone declares a UNISOC modem: its log is there without the helper too.
            if (failure.reason != RootFailure.Reason.NO_HELPER || ruledOut.value) throw failure
            noHelper = failure.message.orEmpty()
            status = null
            ModemJournal.add("UNISOC: no AT ring (${failure.message}); the modem is read through the phone's logger alone")
        }
        pollState()
        status?.let { s ->
            ModemJournal.add("UNISOC: mode ${s.mode}, AT ${s.at.ifEmpty { "none" }}" + s.firmware.takeIf { it.isNotEmpty() }?.let { ", fw $it" }.orEmpty())
        }
        try {
            shell.readings(android.readings { if (shell.unisocLogSays) BESIDE_LOG_MS else intervalMs().coerceAtLeast(500) }).collect { reading ->
                pollState()
                emit(if (reading is Reading.Cells) shown(reading) else reading)
            }
        } finally {
            synchronized(helper) { helper.close() }
        }
    }.flowOn(Dispatchers.IO)

    /** [reading] as this source's: the log's cells as they are, and without a log the modem's replies over the ring laid over Android's. */
    private fun shown(reading: Reading.Cells): Reading.Cells {
        val own = reading.copy(snapshot = reading.snapshot.copy(source = SourceKind.UNISOC))
        return if (shell.unisocLogOn) own else runCatching { enrich(reading) }.getOrDefault(own)
    }

    fun shutdown() {
        Thread { runCatching { synchronized(helper) { helper.stop() } } }.start()
    }

    /**
     * Reaches or starts the helper, on a phone that declares a UNISOC modem only: the helper never starts without a
     * declared node to open.
     */
    private fun ensureHelper() = synchronized(helper) {
        if (devices == null) {
            devices = declared(RootShell::ask, RootShell::run) {
                ruledOutState.value = true
                ModemJournal.add("UNISOC: this phone declares no UNISOC modem; read as Qualcomm")
            }
        }
        helper.ensure()
    }

    private fun request(body: JSONObject): JSONObject = asked { helper.request(body) }

    private fun requestBytes(body: JSONObject): Pair<JSONObject, ByteArray> = asked { helper.requestBytes(body) }

    /** One [exchange] with the helper, started again if it is gone; one that could not start in this run is not tried anew. */
    private fun <T> asked(exchange: () -> T): T = synchronized(helper) {
        noHelper?.let { throw IOException(it.ifEmpty { "the root helper did not start" }) }
        try {
            exchange()
        } catch (_: IOException) {
            ensureHelper()
            exchange()
        }
    }

    private fun at(command: String): String? {
        val reply = runCatching { request(JSONObject().put("cmd", "at").put("line", command)) }.getOrNull() ?: return null
        if (!reply.optBoolean("ok")) return null
        val fin = reply.optString("final")
        if (fin != "OK") return null
        return reply.optString("reply")
    }

    private fun pollState() {
        val s = runCatching { request(JSONObject().put("cmd", "state")) }.getOrNull() ?: return
        if (!s.optBoolean("ok")) return
        status = UnisocStatus(
            mode = s.optString("mode", "none"),
            at = s.optString("at"),
            diag = s.optString("diag"),
            log = s.optString("log"),
            firmware = s.optString("fw"),
            bytes = s.optLong("bytes"),
            rate = s.optLong("rate"),
            ageMs = s.optLong("age", -1),
            frames = s.optLong("frames"),
            error = s.optString("error"),
            logError = s.optString("log_error"),
        )
    }

    private fun enrich(reading: Reading.Cells): Reading.Cells =
        enrich(reading, status?.at?.isNotEmpty() == true, { at(it) }) { cells ->
            if (!mismatchSaid) {
                mismatchSaid = true
                ModemJournal.add("UNISOC: the modem's AT ring reports another cell than Android ($cells); its figures are left out")
            }
        }

    /** Debug archive state JSON. */
    fun stateJson(): String? = runCatching { request(JSONObject().put("cmd", "state")).toString() }.getOrNull()

    companion object {
        const val HELPER_VERSION = "4"

        /**
         * [reading] with the modem's replies overlaid where they are the cells of the SIM in slot 0 (else the first).
         * [at] gives a line's reply when it ended in OK, else null; [hasAt]: the helper holds an AT path.
         */
        internal fun enrich(reading: Reading.Cells, hasAt: Boolean, at: (String) -> String?, mismatch: (String) -> Unit): Reading.Cells {
            if (!hasAt || reading.snapshot.sims.isEmpty()) {
                return reading.copy(snapshot = reading.snapshot.copy(source = SourceKind.UNISOC))
            }
            val main = reading.snapshot.sims.firstOrNull { it.slot == 0 } ?: reading.snapshot.sims.first()
            val rat = main.primary?.rat
            // Asked only where UnisocDecode.merge can take the reply: LTE on an LTE primary (or none), the NR leg beside it
            // where Android says NSA or names no mode, NR on an NR primary.
            val lte = if (rat == null || rat == Rat.LTE) at("AT+SPENGMD=0,6,0")?.let(UnisocDecode::parseLteServing).orEmpty() else emptyList()
            val nsa = main.mode == NetworkMode.NR_NSA || main.mode == NetworkMode.NONE
            val nr = if (rat == null || rat == Rat.NR || (rat == Rat.LTE && nsa)) at("AT+SPENGMD=0,14,1")?.let(UnisocDecode::parseNrServing) else null
            val neighbors = if (lte.isNotEmpty()) at("AT+SPENGMD=0,6,6")?.let(UnisocDecode::parseLteNeighbors).orEmpty() else emptyList()
            val gsm = if (rat == Rat.GSM) at("AT+SPENGMD=0,0,0")?.let(UnisocDecode::parseGsmServing) else null
            // +CESQ names no cell: only where the ring can speak for no other SIM.
            val cesq = if (lte.isEmpty() && nr == null && gsm == null && reading.snapshot.sims.size == 1) at("AT+CESQ")?.let(UnisocDecode::parseCesq) else null
            return UnisocDecode.merge(reading, lte, nr, neighbors, gsm, cesq, slot = main.slot, mismatch = mismatch)
        }

        private const val SHELL_MS = 10_000L

        /** Between Android's readings beside a modem log that has every SIM's cells: they were most of the app's work then. What changes it tells at once. */
        const val BESIDE_LOG_MS = 4_000L

        /**
         * The phone's declared modem nodes, read as root through [run] once [ask] grants it. A phone that declares none
         * is ruled out ([ruleOut]) and fails with [RootFailure.Reason.NO_HELPER]; a shell that fails on the way is
         * [RootFailure.Reason.LOST], so it is tried again.
         */
        internal fun declared(ask: () -> RootAccess, run: (String, Long) -> RootShell.Result?, ruleOut: () -> Unit): UnisocDevices {
            when (ask()) {
                RootAccess.NO_SU -> throw RootFailure(RootFailure.Reason.NO_ROOT, "su not found")
                RootAccess.DENIED, RootAccess.UNKNOWN -> throw RootFailure(RootFailure.Reason.NO_ROOT, "root denied")
                RootAccess.GRANTED -> Unit
            }
            fun unread(): Nothing = throw RootFailure(RootFailure.Reason.LOST, "UNISOC: the modem's properties could not be read")
            val said = run(UnisocDevices.QUERY, SHELL_MS)?.takeIf { it.code == 0 } ?: unread()
            val found = UnisocDevices.from(said.out.lines()) { path ->
                val test = run("test -c $path", SHELL_MS) ?: unread()
                if (test.code < 0) unread()
                test.code == 0
            }
            if (found != null) return found
            ruleOut()
            throw RootFailure(RootFailure.Reason.NO_HELPER, "this phone declares no UNISOC modem")
        }

        private val ruledOutState = MutableStateFlow(false)

        /**
         * True once this phone was found to declare no UNISOC modem, for the rest of the process: [likely] is false from
         * then on, and the modem is read as Qualcomm.
         */
        val ruledOut: StateFlow<Boolean> get() = ruledOutState

        /** The SoC maker Android names from 12 on, exact: "Spreadtrum" on every build seen, "Unisoc" its current name. */
        private val MAKERS = setOf("spreadtrum", "unisoc")

        /**
         * `ro.board.platform` of UNISOC phones with Android 9 to 11, where Android names no SoC maker: SC7731E,
         * SC9832E, SC9863A, T310, T610 / T618, T606 / T612 / T616, and the 5G ums9620 and ud710. Exact values only.
         */
        internal val PLATFORMS = setOf("sp7731e", "sp9832e", "sp9863a", "ums312", "ums512", "ums9230", "ums9620", "ums9632", "ud710", "uds710")

        /**
         * `ro.board.platform`, read once per process. Apps may read it: Android 9 to 11 give it the default label, 12
         * exports it.
         */
        private val platform: String? by lazy {
            val viaApi = runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "ro.board.platform") as? String }.getOrNull()
            viaApi?.takeIf { it.isNotEmpty() } ?: com.efira.app.modem.mtk.MediatekSource.systemProperty("ro.board.platform").ifEmpty { null }
        }

        /** True when this phone carries a UNISOC modem, by positive evidence only, and it was not [ruledOut]. */
        fun likely(): Boolean =
            likely(ruledOut.value, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else null, platform)

        internal fun likely(ruledOut: Boolean, maker: String?, platform: String?): Boolean = !ruledOut && likely(maker, platform)

        /** UNISOC by the SoC maker Android names ([maker], null before Android 12) or the board platform, exact. */
        internal fun likely(maker: String?, platform: String?): Boolean =
            maker?.trim()?.lowercase() in MAKERS || platform?.trim()?.lowercase() in PLATFORMS
    }
}
