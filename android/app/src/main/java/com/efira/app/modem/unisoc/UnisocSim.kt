package com.efira.app.modem.unisoc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.NrDuplexing
import com.efira.app.modem.NrFrameTracker
import com.efira.app.modem.RachReason
import com.efira.app.modem.RachResult
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SightCollector
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SipText
import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.mtk.MtkRach
import com.efira.app.modem.mtk.MtkSignal
import com.efira.app.modem.ordered
import com.efira.app.modem.qc.DebugDrx
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagLteNeighbour
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagNrNeighbour
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.IphoneTrace
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.NrLayerRates
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.SourceTotals
import com.efira.app.modem.qc.gsmBandForArfcn
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.lteBandsForEarfcn
import com.efira.app.modem.qc.nrBandFitsArfcn
import com.efira.app.modem.qc.nrBandsHolding
import com.efira.app.modem.qc.nrMaxResourceBlocks
import com.efira.app.modem.qc.nrWidthMhz
import com.efira.app.modem.qc.orNone
import com.efira.app.modem.qc.toJson
import java.util.Locale
import java.util.TreeMap
import org.json.JSONObject

/**
 * One SIM in the log of a UNISOC modem ([UnisocTrace], which reads the blocks and tells the SIMs apart): the cells it is on and near, its random
 * accesses, scheduling, rates and calls, from the stack's signals and the physical layer's points ([air]).
 *
 * Read from logs of one firmware (UMS9632, 5G_MODEM_V2_24A) on 5G SA and NSA, LTE with an SCell, and 2G: signal codes and
 * layouts may differ in another, so a measurement is taken only at its known lengths and with values its technology can have. [decoder] reads an
 * NR cell's network from its SIB1 and a leg's width from RRC; [message] hears the signalling.
 */
internal class UnisocSim(
    /** From 0. */
    var slot: Int,
    private val log: UnisocTrace, private val decoder: MessageDecoder?, private val message: (QcLogRaw) -> Unit,
) {
    /** When the physical layer last told of a connection of this SIM. */
    var connectedAt = -1_000_000L

    /** Takes the signal [key] from the task [from], its body of [length] at [body] and what follows it up to [end]; false for one not read. */
    fun take(key: Int, from: Int, b: ByteArray, body: Int, length: Int, end: Int, at: Long): Boolean {
        val module = key shr 16
        if (rrc(key, b, body, length, end, at) || nas(module, from, b, body + length, end, at) || sip(key, b, body, length, at)) return true
        if (module == GSM && two.take(key and 0xFFFF, from, b, body, length, at)) return true
        return when (key) {
            LTE_SERVING -> length == 28 && b.u16(body + 2) == 24 && lteServing(b, body, at)
            LTE_CHANNEL -> length == 2856 && b.u16(body + 2) == 2852 && lteChannel(b, body, at)
            LTE_OTHERS -> length == 4252 && b.u16(body + 2) == 4248 && lteOthers(b, body, at)
            LTE_EVENT -> eventAt(b, body, length, 3_001, 48)?.let { lteCell(b, it, body + length, at) }
                ?: eventAt(b, body, length, 3_002, RATES)?.let { rates(b, it, at, nr = false) } ?: false
            NR_EVENT -> eventAt(b, body, length, 9_000, 32)?.let { nrCell(b, it) } ?: eventAt(b, body, length, 9_500, RATES)?.let { rates(b, it, at, nr = true) } ?: false
            NR_CHANNEL -> length == 2080 && b.u16(body + 2) == 2076 && nrChannel(b, body, at)
            LTE_LAYERS -> length == 208 && b.u16(body + 2) == 204 && lteLayers(b, body, at)
            LTE_REPORT -> length == 732 && b.u16(body + 2) == 728 && lteReport(b, body, at)
            LTE_ACCESS -> length == 40 && b.u16(body + 2) == 36 && lteAccess(b, body, at)
            NR_LAYERS -> length == 352 && b.u16(body + 2) == 348 && nrLayers(b, body, at)
            NR_SCHEDULING -> length == 1216 && b.u16(body + 2) == 1212 && nrScheduling(b, body, at)
            NR_SERVING -> length == 3508 && b.u16(body + 2) == 3504 && nrServing(b, body, at)
            GSM_EVENT -> eventAt(b, body, length, 5_000, 24)?.let { gsmCell(b, it, at) } == true
            else -> false
        }
    }

    /** Where an event for the phone's statistics begins: [8] u32 its [number], [12] u32 its length, of [least] at least, [24] itself. */
    private fun eventAt(b: ByteArray, p: Int, length: Int, number: Int, least: Int): Int? =
        (p + EVENT_HEAD).takeIf { length >= EVENT_HEAD + least && b.u32(p + 8) == number.toLong() && b.u32(p + 12) >= least }

    // ── Messages ──────────────────────────────────────────────────────────

    /** The message after a signal's body, [at]; null without one. */
    private fun attached(b: ByteArray, at: Int, end: Int): ByteArray? {
        if (at + 4 > end || b.u16(at) != ATTACHED) return null
        val n = b.u16(at + 2)
        return if (n == 0 || at + 4 + n > end) null else b.copyOfRange(at + 4, at + 4 + n)
    }

    /** An RRC message, or a block of 2G's broadcast. */
    private fun rrc(key: Int, b: ByteArray, p: Int, length: Int, end: Int, at: Long): Boolean {
        val lte = LTE_RRC[key]
        val nr = NR_RRC[key]
        if (lte != null || nr != null) {
            var pdu = attached(b, p + length, end) ?: return false
            if (lte == 700 || nr == 1300) pdu = pdu.copyOf(minOf(pdu.size, MIB_BYTES))
            val pci = if (lte != null) b.u32(p + 12) else b.u32(p + 8)
            // The signal has the cell's PCI, not its channel: that of the cell camped on or named last, where it is the same.
            val camped = if (lte != null) carriers[1] else serving
            val near = listOf(camped?.let { key(it.channel, it.pci) }, if (lte != null) lteNamed else nrNamed)
            val channel = near.firstOrNull { it != null && it and 0xFFFF == pci }?.let { (it shr 16).toInt() }
            say(at, lte ?: nr!!, pdu, channel, pci.toInt())
            if (nr == 1310 && decoder != null) sib1(at, pdu, pci.toInt())
            when (lte) {
                703 -> leg(at, pdu)
                // The first bits of an uplink message on the common channel: c1, then re-establishment or a request.
                705 -> asked = Asked(at, if (pdu[0].toInt() and 0x40 != 0) RachReason.CONNECTION_REQUEST else RachReason.RADIO_LINK_FAILURE)
                702 -> accesses.lastOrNull { it.asked && it.answeredAt == null }?.answeredAt = at
            }
            // c1, then set-up, resume, re-establishment or a request for system information.
            if (nr == 1301 || nr == 1312) {
                MtkSignal.log(QcLogRaw(0, at, 1, MtkSignal.OTA, MtkSignal.otaPayload(nr, null, null, pdu)))?.let { runCatching { decoder?.decode(it) }.getOrNull() }?.let(::drx)
            }
            if (nr == 1313) nrAsked = Asked(at, NR_REASONS[pdu[0].toInt() ushr 5 and 3])
            return true
        }
        // Layer 2 frames of 23 octets from the pseudo length on; the same block goes to a second task too.
        when (key) {
            GSM_BROADCAST -> if ((b.u8(p - SIGNAL_HEAD + 14) == GSM_LAYER1 || b.u8(p - SIGNAL_HEAD + 15) in GSM_STACK) && length >= 14 + GSM_FRAME) {
                say(at, GSM_RR, b.copyOfRange(p + 14, p + 14 + GSM_FRAME))
            }
            GSM_SACCH -> if (length >= 16) {
                val n = b.u32(p + 12)
                if (n in 3..GSM_FRAME.toLong() && 16 + n <= length) say(at, GSM_RR, b.copyOfRange(p + 16, p + 16 + n.toInt()))
            }
            else -> return false
        }
        return true
    }

    /** The UDP payload at [from] of the SIM's call, [size] bytes long, at the modem's [tick]: a call's RTP is counted. */
    fun packet(up: Boolean, b: ByteArray, from: Int, stop: Int, size: Int, at: Long, tick: Long) {
        (if (up) rtpUp else rtpDown).take(b, from, stop, size, at, tick) { type ->
            codecs[type]?.let { if (it.startsWith("telephone-event", ignoreCase = true)) 0 else it.split('/').getOrNull(1)?.toIntOrNull() }
        }
    }

    /** A NAS message by its first octet's protocol; the protected copies of those sent are left out. */
    private fun nas(module: Int, from: Int, b: ByteArray, p: Int, end: Int, at: Long): Boolean {
        if (module !in NAS) return false
        val pdu = attached(b, p, end) ?: return false
        val first = pdu[0].toInt() and 0xFF
        val id = when (module) {
            // Plain, or a service request, whose header is a type of its own (TS 24.301 §9.3.1).
            EMM -> 801.takeIf { first and 15 == 7 && (first shr 4 == 0 || first shr 4 == 12) }
            ESM -> 801.takeIf { first and 15 == 2 }
            MM5G -> 804.takeIf { first == 0x7E && pdu.size > 2 && pdu[1].toInt() and 15 == 0 }
            SM5G -> 803.takeIf { first == 0x2E }
            else -> (if (from in GSM_NAS_TASKS) 401 else 402).takeIf { first and 15 in OLD_NAS }
        } ?: return false
        say(at, id, pdu)
        return true
    }

    private fun say(at: Long, id: Int, pdu: ByteArray, channel: Int? = null, pci: Int? = null) =
        message(QcLogRaw(log.next(), at, slot + 1, MtkSignal.OTA, MtkSignal.otaPayload(id, channel, pci, pdu)))

    /**
     * SIP the IMS stack sent or got, before and after IPsec: [4] the SIM's number in brackets, [7] the method or status, [20] u32 length,
     * [24] u32 address, [28] u16 24, [30] u16 the length again, [32] the text. Over Wi-Fi the tunnel's own packets (IKE, keep-alives)
     * come by the same signals.
     */
    private fun sip(key: Int, b: ByteArray, p: Int, length: Int, at: Long): Boolean {
        if (key != SIP_SENT && key != SIP_GOT || length < SIP_HEAD) return false
        val size = b.u16(p + 30)
        if (b.u16(p + 28) != 24 || b.u32(p + 20) != size.toLong() || size == 0 || SIP_HEAD + size > length) return false
        val text = b.copyOfRange(p + SIP_HEAD, p + SIP_HEAD + size)
        if (!SIP_LINE.containsMatchIn(String(text, 0, minOf(size, 2_000), Charsets.ISO_8859_1))) return true
        message(L3.sipLog(log.next(), at, slot + 1, key == SIP_SENT, text))
        val sip = SipText(String(text, Charsets.ISO_8859_1))
        if (sip.codecs.isNotEmpty()) {
            codecs = sip.codecs
            log.onCall(this)
        }
        return true
    }

    /** The payload types of the last SDP, with their encodings ("AMR-WB/16000"). */
    private var codecs = emptyMap<Int, String>()
    private val rtpDown = RtpCount()
    private val rtpUp = RtpCount()

    /** 2G beyond its cell and broadcast. */
    private val two = UnisocGsm { at, id, pdu -> say(at, id, pdu) }

    /** What RRC gave for the NR cells it added beside LTE, by key: no event names a leg. */
    private val legs = HashMap<Long, NrDuplexing>()

    /** Subcarrier spacing, kHz, of an NR carrier: of a leg by its key, of a standalone cell by its NCI. The step of the timing advance follows from it. */
    private val legSpacing = HashMap<Long, Int>()
    private val cellSpacing = HashMap<Long, Int>()

    /** The uplink's, in whose steps the advance is told (TS 38.213 4.2), else the downlink's; null under [common] that has neither. */
    private fun spacing(common: AsnNode?): Int? = (common?.find("frequencyInfoUL") ?: common?.find("frequencyInfoDL") ?: common?.find("frequencyInfoDL-SIB"))
        ?.find("scs-SpecificCarrierList")?.find("subcarrierSpacing")?.value?.removePrefix("kHz")?.toIntOrNull()
    private var decoded: Pair<L3Message, AsnNode?>? = null
    private val frames = decoder?.let { d -> NrFrameTracker { said -> (decoded?.takeIf { it.first === said } ?: (said to d.decode(said)).also { decoded = it }).second } }

    private fun leg(at: Long, pdu: ByteArray) {
        val frames = frames ?: return
        val said = MtkSignal.log(QcLogRaw(0, at, 1, MtkSignal.OTA, MtkSignal.otaPayload(703, null, null, pdu))) ?: return
        if (runCatching { frames.on(said) }.getOrDefault(false)) {
            nrAsked = Asked(at, RachReason.HANDOVER)
            log.onNr(this)
            frames.snapshot()[0]?.secondary?.let { legs[key(it.ssbArfcn?.toInt() ?: return@let, it.pci ?: return@let)] = it.pcell ?: return@let }
        }
        val tree = decoded?.takeIf { it.first === said }?.second ?: runCatching { decoder?.decode(said) }.getOrNull()
        decoded = null
        if (tree?.find("mobilityControlInfo") != null) asked = Asked(at, RachReason.HANDOVER)
        tree?.let(::drx)
        val added = tree?.find("reconfigurationWithSync")?.find("spCellConfigCommon") ?: return
        val cell = frames.snapshot()[0]?.secondary ?: return
        spacing(added)?.let { legSpacing[key(cell.ssbArfcn?.toInt() ?: return, cell.pci ?: return)] = it }
    }

    /** NR's DRX in connected mode as RRC last set it; null while it is off. */
    private var drx: DebugDrx? = null

    private fun drx(tree: AsnNode) {
        val set = tree.find("mac-CellGroupConfig")?.find("drx-Config") ?: return
        fun ms(name: String) = set.find(name)?.value?.removePrefix("ms")?.toIntOrNull()
        val long = set.find("drx-LongCycleStartOffset")?.children?.firstOrNull()?.name?.removePrefix("ms")?.toIntOrNull()
        val on = set.find("drx-onDurationTimer")
        drx = if (long == null) null else DebugDrx(
            // Under a millisecond in 1/32 of one (TS 38.331).
            onDurationMs = on?.find("milliSeconds")?.value?.removePrefix("ms")?.toDoubleOrNull() ?: on?.find("subMilliSeconds")?.value?.toDoubleOrNull()?.div(32),
            inactivityMs = ms("drx-InactivityTimer"), longCycleMs = long, shortCycleMs = ms("drx-ShortCycle"), shortCycles = set.find("drx-ShortCycleTimer")?.value?.toIntOrNull(),
            retransmissionDown = set.find("drx-RetransmissionTimerDL")?.value?.removePrefix("sl")?.toIntOrNull(),
            retransmissionUp = set.find("drx-RetransmissionTimerUL")?.value?.removePrefix("sl")?.toIntOrNull(),
        )
    }

    // ── Random access ─────────────────────────────────────────────────────

    /** What RRC sent, or was told, that a random access follows. */
    private class Asked(val at: Long, val reason: RachReason?)

    /** A random access the stack told of, until the physical layer's points of it have come and RRC's answer to a request. */
    private class Access(val at: Long, val frame: Int, val subframe: Int, val reason: RachReason?) {
        val asked get() = reason == RachReason.CONNECTION_REQUEST || reason == RachReason.RADIO_LINK_FAILURE
        var answeredAt: Long? = null
    }

    private var asked: Asked? = null
    private var nrAsked: Asked? = null
    private val accesses = ArrayDeque<Access>()
    private val tries = ArrayDeque<UnisocAir.Try>()
    /** NR's tries with the stack's time at which they came: no signal of the stack names an NR access. */
    private val nrTries = ArrayDeque<Pair<UnisocAir.Try, Long>>()

    private class Advance(val at: Long, val steps: Int, val pci: Int?) {
        /** The NR cell first measured after it. */
        var key: Long? = null
    }

    private var lteAdvance: Advance? = null
    private var nrAdvance: Advance? = null

    val air = UnisocAir { tried ->
        if (tried.nr) nrTries.addLast(tried to maxOf(log.written, tried.at)) else tries.addLast(tried)
        if (tries.size > MOST_TRIES) tries.removeFirst()
        if (nrTries.size > MOST_TRIES) nrTries.removeFirst()
    }

    /** A random access done: [32] u16 the preamble's subframe, [34] its frame, on the cell's clock. */
    private fun lteAccess(b: ByteArray, p: Int, at: Long): Boolean {
        val subframe = b.u16(p + 32)
        val frame = b.u16(p + 34)
        if (subframe > 9 || frame > 1023) return false
        accesses.addLast(Access(at, frame, subframe, asked?.takeIf { at - it.at in 0..ASKED_MS }?.reason))
        asked = null
        if (accesses.size > MOST_TRIES) accesses.removeFirst()
        return true
    }

    /** Tells of the accesses that are whole by [now], or have waited long enough. */
    fun settle(now: Long) {
        while (true) {
            val done = accesses.firstOrNull() ?: break
            val found = tries.indexOfLast { it.frame == done.frame && it.slot == done.subframe }
            if (now - done.at in 0..WAIT_MS && (found < 0 || done.asked && done.answeredAt == null)) break
            accesses.removeFirst()
            val own = if (found < 0) emptyList() else {
                // The preambles before it that nobody answered are of the same access.
                val last = tries[found]
                val from = (found downTo 0).takeWhile { it == found || tries[it].advance == null && last.at - tries[it].at < ASKED_MS }.last()
                List(found - from + 1) { tries[from + it] }.also { repeat(found + 1) { tries.removeFirst() } }
            }
            tell(done, own)
        }
        while (true) {
            val (tried, at) = nrTries.firstOrNull() ?: break
            // RRC's request may be log.written after the preamble it is for.
            if (now - at in 0..ASKED_MS) break
            nrTries.removeFirst()
            tell(tried, at)
        }
    }

    private fun say(at: Long, code: Int, vararg fields: Pair<String, Any?>) {
        val o = JSONObject()
        for ((name, value) in fields) if (value != null) o.put(name, value)
        message(QcLogRaw(log.next(), at, slot + 1, code, o.toString().toByteArray()))
    }

    private fun dbm(sixteenths: Int?): Int? = sixteenths?.let { Math.round(it / 16.0).toInt() }

    private fun tell(access: Access, own: List<UnisocAir.Try>) {
        val at = access.at
        say(at, MtkRach.CODE_TRIGGER, "reason" to access.reason?.ordinal, "known" to true)
        own.forEachIndexed { i, tried ->
            val answered = i == own.lastIndex
            say(
                at, MtkRach.CODE_MSG1, "preamble" to tried.preamble, "tx" to dbm(tried.power),
                "frame" to if (answered) access.frame else null, "subframe" to if (answered) access.subframe else null,
                // TS 36.321 5.1.4, with one PRACH a subframe.
                "ra_rnti" to if (answered) access.subframe + 1 else null,
            )
            if (!answered) say(at, MtkRach.CODE_END, "counter" to i + 1, "result" to RachResult.NO_RESPONSE.ordinal)
        }
        if (own.isEmpty()) say(at, MtkRach.CODE_MSG1, "frame" to access.frame, "subframe" to access.subframe, "ra_rnti" to access.subframe + 1)
        val last = own.lastOrNull()
        say(at, MtkRach.CODE_MSG2, "ta" to last?.advance, "rnti" to last?.rnti)
        val passed = access.answeredAt
        if (passed != null) say(passed, MtkRach.CODE_MSG4, "passed" to true)
        // A handover's is over with the response, a request's with RRC's answer; how another's contention ended nothing tells.
        val won = passed != null || access.reason == RachReason.HANDOVER
        val cell = carriers[1]?.takeIf { last?.pci == null || it.pci == last.pci }
        say(
            passed ?: at, MtkRach.CODE_END, "counter" to own.size.takeIf { it > 0 }, "result" to if (won) RachResult.SUCCESS.ordinal else null,
            "earfcn" to cell?.channel, "pci" to (last?.pci ?: cell?.pci),
        )
        val advance = last?.advance
        lteAdvance = if (advance != null && last.pci != null) Advance(at, advance, last.pci) else null
    }

    private fun tell(tried: UnisocAir.Try, at: Long) {
        if (nrTried == 0) {
            say(at, MtkRach.CODE_NR_TRIGGER, "reason" to nrAsked?.takeIf { at - it.at in -ASKED_MS..ASKED_MS }?.reason?.let { NR_CODES[it] })
            nrAsked = null
        }
        // A slot is a subframe at 15 kHz, and with more of them in a frame the subframe is not known from it.
        fun subframe(slot: Int?) = slot?.takeIf { nrOnePerMs && it <= 9 }
        say(
            at, MtkRach.CODE_NR_TRY, "counter" to ++nrTried, "preamble" to tried.preamble, "tx" to dbm(tried.power),
            "result" to if (tried.served) 0 else if (tried.advance == null) 1 else null, "answered" to (tried.advance != null),
            "frame" to tried.frame, "subframe" to subframe(tried.slot), "rar_frame" to tried.answerFrame, "rar_subframe" to subframe(tried.answerSlot),
            // TS 38.321 5.1.3, with the PRACH in a slot's first symbol and one in frequency: the response came to it each time.
            "rnti" to tried.rnti, "ta" to tried.advance, "ra_rnti" to tried.slot?.let { 1 + 14 * it },
        )
        val advance = tried.advance ?: return
        nrTried = 0
        nrAdvance = Advance(at, advance, null)
    }

    /** NR preambles without a response so far: the next one is of the same access. */
    private var nrTried = 0

    /** The NR cell in use has 15 kHz, one slot a subframe: its band is a paired one. */
    private val nrOnePerMs get() = serving?.let { cell -> nrBandsHolding(cell.channel.toLong()).none { it in SightCollector.UNPAIRED } } == true

    /** The network an NR cell's SIB1 names: the event with its name has only its NCI. */
    private fun sib1(at: Long, pdu: ByteArray, pci: Int) {
        val said = QcLogRaw(0, at, 1, MtkSignal.OTA, MtkSignal.otaPayload(1310, null, pci, pdu))
        val named = MtkSignal.log(said)?.let { IphoneTrace.nrSib1(it, decoder!!) } ?: return
        nrNetworks[named.cellId ?: return] = named
        MtkSignal.log(said)?.let { runCatching { decoder?.decode(it) }.getOrNull() }?.let { spacing(it.find("servingCellConfigCommon")) }?.let { cellSpacing[named.cellId] = it }
    }

    // ── Cells ─────────────────────────────────────────────────────────────

    /**
     * One cell's measurement. [rx]: RSRP by antenna, [rxSecond]: RSRQ of LTE, SINR of NR. [leg]: an NR cell beside LTE. [exact]:
     * as measured, not after RRC's filter.
     */
    private class Level(
        val at: Long, val channel: Int, val pci: Int, val rsrp: Double, val rsrq: Double, val sinr: Double, val rssi: Double? = null,
        val rx: List<Double?>? = null, val rxSecond: List<Double?>? = null, val beam: Int? = null, val leg: Boolean = false, val exact: Boolean = true,
    )

    /** A cell as the stack names it with its identity. */
    private class LteName(
        val mcc: String, val mnc: String, val tac: Int, val id: Long, val ulEarfcn: Int?, val band: Int, val khz: Int?,
    )
    private class NrName(val nci: Long, val band: Int, val mhz: Int?)
    private class GsmCell(val at: Long, val mcc: String, val mnc: String, val lac: Int, val id: Int, val arfcn: Int, val bsic: Int, val dbm: Double)

    /** The cell named last, by its key ([key]). */
    private var lteNamed: Long? = null
    private var nrNamed: Long? = null
    private val lteNames = HashMap<Long, LteName>()
    private val nrNames = HashMap<Long, NrName>()
    private val nrNetworks = HashMap<Long, IphoneTrace.Named>()

    /** The width of an SCell by its key, kHz, as the last event with the PCell named it. */
    private val widths = HashMap<Long, Int>()

    /** LTE's carriers by number, 1 the PCell; every cell of LTE and of NR measured, the serving ones too. */
    private val carriers = TreeMap<Int, Level>()
    private val lte = HashMap<Long, Level>()
    private val nr = HashMap<Long, Level>()
    private val beams = HashMap<Long, Level>()

    /** The NR cell camped on, or the leg beside LTE. */
    private var serving: Level? = null
    private var gsm: GsmCell? = null

    private var lastChannel: ByteArray? = null
    private var lastChannelOf = 0

    private fun key(channel: Int, pci: Int) = channel.toLong() shl 16 or pci.toLong()

    private fun carrier(number: Int, level: Level) {
        if (number !in 1..8) return
        val before = carriers.put(number, level)
        // A handover: the SCells were the cell's before.
        if (number == 1 && before != null && key(before.channel, before.pci) != key(level.channel, level.pci)) carriers.keys.removeAll { it > 1 }
    }

    /** When the serving channel was last measured [falselyLoud]: the signal after it repeats the level. */
    private var tooLoud = -1_000L

    /**
     * Whether [level] was taken with the gain of the other SIM's reception. While that one is connected, up to a fifth of this one's measurements come
     * 27 to 50 dB too high, all cells at once and for up to 2 s: over the most a phone is made to receive, or far over the same cell's last level. One
     * of [another] channel, often not measured before, is taken for such above [LOUD_NEIGHBOUR]: theirs came at -17 to -39 dBm, true ones at -60 and less.
     */
    private fun falselyLoud(level: Level, another: Boolean = false): Boolean {
        if (!log.busyBeside(this, level.at)) return false
        if ((level.rssi ?: -140.0) > (if (another) LOUD_NEIGHBOUR else MAX_INPUT)) return true
        val last = lte[key(level.channel, level.pci)] ?: return false
        return level.at - last.at in 0..NEIGHBOUR_MS && level.rsrp - last.rsrp > FALSE_JUMP
    }

    /** [8] i32 RSSI, [12] u32 EARFCN, [16] u16 PCI, [18] i16 SINR (1/16 dB), [20] i16 RSRP, [22] i16 RSRQ (whole), [26] u16 carrier. */
    private fun lteServing(b: ByteArray, p: Int, at: Long): Boolean {
        if (at - tooLoud in 0..100) return true
        val level = lteLevel(
            at, b.u32(p + 12), b.u16(p + 16), b.i16(p + 20) * 1.0, b.i16(p + 22) * 1.0, b.i16(p + 18) / STEPS, b.u32(p + 8).toInt() * 1.0,
        ) ?: return false
        // The list below holds the same measurement in finer steps.
        val finer = lte[key(level.channel, level.pci)]?.takeIf { at - it.at < 1_000 }
        if (finer == null) lte[key(level.channel, level.pci)] = level
        carrier(b.u16(p + 26), finer ?: level)
        return true
    }

    /**
     * A serving channel's cells, 16 entries from [32], the serving cell first; [544] u32 EARFCN, [550] u16 carrier. The list
     * is kept between reports, with no word of which entries are new: one that did not change was not measured again.
     */
    private fun lteChannel(b: ByteArray, p: Int, at: Long): Boolean {
        val earfcn = b.u32(p + 32 + ENTRIES)
        val number = b.u16(p + 38 + ENTRIES)
        val list = b.copyOfRange(p + 32, p + 32 + ENTRIES)
        val first = lteEntry(list, 0, earfcn, at) ?: return false
        if (falselyLoud(first)) {
            tooLoud = at
            return true
        }
        lte[key(first.channel, first.pci)] = first
        carrier(number, first)
        lastChannel?.takeIf { lastChannelOf == first.channel }?.let { last ->
            for (i in 1 until 16) {
                val o = i * ENTRY
                if ((o until o + ENTRY).any { list[it] != last[it] }) lteEntry(list, o, earfcn, at)?.takeUnless(::falselyLoud)?.let { lte[key(it.channel, it.pci)] = it }
            }
        }
        lastChannel = list
        lastChannelOf = first.channel
        return true
    }

    /** Eight channels from [20], each 16 entries, u32 EARFCN, u16 how many of the entries are its own (the rest: old). */
    private fun lteOthers(b: ByteArray, p: Int, at: Long): Boolean {
        var any = false
        for (i in 0 until 8) {
            val o = p + 20 + i * (ENTRIES + 16)
            val earfcn = b.u32(o + ENTRIES)
            val count = b.u16(o + ENTRIES + 4)
            if (earfcn == 0L || count > 16) continue
            for (k in 0 until count) lteEntry(b, o + k * ENTRY, earfcn, at)?.let {
                if (!falselyLoud(it, another = true)) lte[key(it.channel, it.pci)] = it
                any = true
            }
        }
        return any
    }

    /**
     * [0] u32 the cell's place in the 10 ms frame, [4] i16 RSRP, [6] u16 PCI, [8] i16 RSRQ, [10] i16 SINR, [12] i16 × 4
     * RSRP by antenna, [20] i16 × 4 RSRQ by antenna, [28] i16 RSSI. Levels in 1/16 dB: RSRQ − RSRP + RSSI is then 10 log N
     * of a whole number of resource blocks (100 of a 20 MHz serving channel, 25 of the others).
     */
    private fun lteEntry(b: ByteArray, o: Int, earfcn: Long, at: Long): Level? = if (b.i16(o + 4) == 0) null else lteLevel(
        at, earfcn, b.u16(o + 6), b.i16(o + 4) / STEPS, b.i16(o + 8) / STEPS, b.i16(o + 10) / STEPS, b.antenna(o + 28),
        antennas(4) { b.antenna(o + 12 + 2 * it) }, antennas(4) { b.antenna(o + 20 + 2 * it) },
    )

    /** Null for values no LTE cell has (TS 36.133 reporting ranges, extended): another layout. */
    private fun lteLevel(
        at: Long, earfcn: Long, pci: Int, rsrp: Double, rsrq: Double, sinr: Double, rssi: Double?, rx: List<Double?>? = null,
        rxRsrq: List<Double?>? = null,
    ): Level? {
        if (earfcn !in 0..MAX_EARFCN || pci !in 0..503 || rsrp !in RSRP || rsrq !in RSRQ || rsrq > LTE_RSRQ_MOST || lteBandForEarfcn(earfcn.toInt()) == null) return null
        return Level(at, earfcn.toInt(), pci, rsrp, rsrq, sinr, rssi?.takeIf { it in -140.0..30.0 }, rx, rxRsrq)
    }

    /**
     * Event 3001, the LTE cells: u16 MCC, u16 MNC, u16 the MNC's digits, [8] u32 TAC, [12] u32 ECI, then the carriers from
     * [16], 56 bytes each: [0] u16 resource blocks, [16] u32 EARFCN, [20] u32 uplink EARFCN, [24] u16 band, [26] u16 PCI.
     * Before the cell's SIB1 it has no ECI; all ones: not known.
     */
    private fun lteCell(b: ByteArray, e: Int, end: Int, at: Long): Boolean {
        val mcc = b.u16(e)
        val mnc = b.u16(e + 2)
        val tac = b.u32(e + 8)
        val id = b.u32(e + 12)
        if (mcc !in 1..999 || mnc > 999 || tac > 0xFFFF || id !in 1..0xFFFFFFF) return false
        val p = e + CARRIERS
        val earfcn = b.u32(p + 16)
        val band = b.u16(p + 24)
        val pci = b.u16(p + 26)
        if (earfcn > MAX_EARFCN || pci > 503 || band !in lteBandsForEarfcn(earfcn.toInt())) return false
        val name = LteName(
            threes(mcc), network(mnc, b.u16(e + 4)), tac.toInt(), id, b.u32(p + 20).takeIf { it in 18_000..MAX_EARFCN }?.toInt(), band,
            LTE_KHZ[b.u16(p)],
        )
        lteNamed = key(earfcn.toInt(), pci)
        lteNames[key(earfcn.toInt(), pci)] = name
        widths.clear()
        for (i in 1 until 8) {
            val o = p + i * CARRIER
            if (o + CARRIER > end) break
            val channel = b.u32(o + 16)
            if (channel in 1..MAX_EARFCN) LTE_KHZ[b.u16(o)]?.let { widths[key(channel.toInt(), b.u16(o + 26))] = it }
        }
        return true
    }

    /**
     * An NR channel's cells: [8] u32 the serving cell's index (0: it is the PCell), [12] u32 NR-ARFCN, [16] u16 PCI, [24] i16 RSRP,
     * RSRQ, SINR, [32] the same of 4 antennas, 8 bytes each, [68] u16 neighbours, [70] u16 beams; the neighbours from [72], 20
     * bytes each: u16 PCI, [4] i16 RSRP, RSRQ, SINR; the beams from [412], 12 bytes each: [1] u8 SSB index, [2] u16 PCI, [4]
     * i16 RSRP, RSRQ, SINR. In 1/16 dB. What follows the counted ones is old.
     */
    private fun nrChannel(b: ByteArray, p: Int, at: Long): Boolean {
        val arfcn = b.u32(p + 12)
        val pci = b.u16(p + 16)
        val neighbours = b.u16(p + 68)
        val count = b.u16(p + 70)
        if (neighbours > 16 || count > 64) return false
        fun level(o: Int, pci: Int, beam: Int?) = nrLevel(at, arfcn, pci, b.i16(o) / STEPS, b.i16(o + 2) / STEPS, b.i16(o + 4) / STEPS, beam)
        val heard = (0 until count).mapNotNull { k ->
            val o = p + 412 + 12 * k
            level(o + 4, b.u16(o + 2), b.u8(o + 1))
        }
        val own = level(p + 24, pci, heard.filter { it.pci == pci }.maxByOrNull { it.rsrp }?.beam) ?: return false
        serving = Level(
            at, own.channel, own.pci, own.rsrp, own.rsrq, own.sinr, beam = own.beam, leg = b.u32(p + 8) != 0L,
            rx = antennas(4) { b.antenna(p + 32 + 8 * it) },
            rxSecond = antennas(4) { k -> b.antenna(p + 32 + 8 * k)?.let { b.i16(p + 36 + 8 * k) / STEPS } },
        )
        for (k in 0 until neighbours) {
            val o = p + 72 + 20 * k
            level(o + 4, b.u16(o), null)?.let { nr[key(it.channel, it.pci)] = it }
        }
        for (beam in heard) if (beam.pci != pci) beams[key(beam.channel, beam.pci) shl 6 or beam.beam!!.toLong()] = beam
        return true
    }

    /**
     * The serving NR cell after RRC's filter: [8] u32 NR-ARFCN, [16] u16 PCI, [20] u16 the serving cell's index, [24] i16 RSRP, RSRQ,
     * SINR, [38] u16 beams, from [40] 16 bytes each: u16 SSB index, i16 RSRP, RSRQ, SINR, u32 whether measured. In 1/100 dB.
     * It comes before the first list above, and with each of them: the list, not filtered, goes first.
     */
    private fun nrServing(b: ByteArray, p: Int, at: Long): Boolean {
        val arfcn = b.u32(p + 8)
        val pci = b.u16(p + 16)
        val best = (0 until minOf(b.u16(p + 38), 64)).map { p + 40 + 16 * it }.filter { b.u32(it + 8) == 1L }.maxByOrNull { b.i16(it + 2) }
        val level = nrLevel(at, arfcn, pci, b.i16(p + 24) / 100.0, b.i16(p + 26) / 100.0, b.i16(p + 28) / 100.0, best?.let { b.u16(it) }) ?: return false
        serving?.let { if (it.exact && it.channel == level.channel && it.pci == pci && at - it.at < 1_000) return true }
        serving = Level(
            at, level.channel, pci, level.rsrp, level.rsrq, level.sinr, beam = level.beam, leg = b.u16(p + 20) != 0, exact = false,
        )
        return true
    }

    /** Null for values no NR cell has (TS 38.133 reporting ranges). */
    private fun nrLevel(at: Long, arfcn: Long, pci: Int, rsrp: Double, rsrq: Double, sinr: Double, beam: Int?): Level? {
        if (arfcn !in 1..3_279_165 || pci !in 0..1007 || rsrp !in RSRP || rsrq !in RSRQ || sinr !in -40.0..60.0 || beam != null && beam > 63) return null
        if (nrBandsHolding(arfcn).isEmpty()) return null
        return Level(at, arfcn.toInt(), pci, rsrp, rsrq, sinr, beam = beam)
    }

    /** Event 9000, the NR cell chosen: [6] u16 PCI, [8] u32 NR-ARFCN, [12] u32 band, [16] u64 NCI, [24] u32 width, MHz; zeros when there is none. */
    private fun nrCell(b: ByteArray, e: Int): Boolean {
        val pci = b.u16(e + 6)
        val arfcn = b.u32(e + 8)
        val band = b.u32(e + 12)
        val nci = b.u32(e + 16) or (b.u32(e + 20) shl 32)
        if (pci > 1007 || band !in 1..1_023 || nci !in 1..0xFFFFFFFFF || !nrBandFitsArfcn(band.toInt(), arfcn)) return false
        nrNamed = key(arfcn.toInt(), pci)
        nrNames[key(arfcn.toInt(), pci)] = NrName(nci, band.toInt(), b.u32(e + 24).takeIf { it in 3..400 }?.toInt())
        return true
    }

    /** Event 5000, the GSM cell: u16 MCC, MNC, the MNC's digits, LAC, [8] u32 cell ID, [12] u16 ARFCN, [19] u8 BSIC, [20] i16 dBm. */
    private fun gsmCell(b: ByteArray, e: Int, at: Long): Boolean {
        val mcc = b.u16(e)
        val mnc = b.u16(e + 2)
        val id = b.u32(e + 8)
        val arfcn = b.u16(e + 12)
        val bsic = b.u8(e + 19)
        val dbm = b.i16(e + 20)
        if (mcc !in 1..999 || mnc > 999 || id > 0xFFFF || arfcn > 1023 || bsic > 63 || dbm !in -115..-30) return false
        gsm = GsmCell(at, threes(mcc), network(mnc, b.u16(e + 4)), b.u16(e + 6), id.toInt(), arfcn, bsic, dbm * 1.0)
        return true
    }

    /** The channel's state the phone reported, by LTE carrier. */
    private class Reported(val at: Long, val rank: Int, val cqi: Int)

    private val reported = arrayOfNulls<Reported>(2)

    /**
     * The physical layer's report every 60 ms of a connection, the PCell's and the first SCell's: [24] and [456] i16 rank, [26] and [458] CQI, as
     * on PUCCH in the same 80 ms (its trace has the bits); 0 before the first report.
     */
    private fun lteReport(b: ByteArray, p: Int, at: Long): Boolean {
        for ((i, from) in REPORTED.withIndex()) {
            val rank = b.i16(p + from)
            val cqi = b.i16(p + from + 2)
            if (rank in 1..4 && cqi in 1..15) reported[i] = Reported(at, rank, cqi)
        }
        return true
    }

    private class Layers(val at: Long, val rates: NrLayerRates)

    private var lteLayers: Layers? = null
    private var nrLayers: Layers? = null

    private fun ByteArray.kbps(at: Int): Double? = u32(at).takeIf { it <= MOST_KBPS }?.let { it * 1_024 / 1e6 }

    private fun layers(at: Long, macDown: Double?, macUp: Double?, rlcDown: Double?, rlcUp: Double?, pdcpDown: Double?, pdcpUp: Double?, phyDown: Double? = null) =
        if (macDown == null || macUp == null) null else Layers(at, NrLayerRates(macDown, macUp, rlcDown, rlcUp, pdcpDown, pdcpUp, phyDown))

    /**
     * LTE's rates by layer, once a second of a connection, in kbit/s of 1024: [44] u32 RLC received, of all carriers, [68] sent, [76] MAC received,
     * [100] sent. MAC's are the events' bytes; PDCP's are only in the events ([pdcp]).
     */
    private fun lteLayers(b: ByteArray, p: Int, at: Long): Boolean {
        val pdcp = pdcp?.takeIf { it.first in at - 1_000..at + 500 }?.second
        lteLayers = layers(at, b.kbps(p + 76), b.kbps(p + 100), b.kbps(p + 44), b.kbps(p + 68), pdcp?.first, pdcp?.second)
        return true
    }

    /** PDCP down and up of LTE alone, Mbit/s: beside NR a bearer's bytes are of both, and NR's report has them. */
    private var pdcp: Pair<Long, Pair<Double?, Double?>>? = null

    /** NR's, every 2 s: [8] u32 PHY sent, [12] MAC, [16] RLC, [20] PDCP; [28] PHY received, [32] MAC, [36] RLC, [40] PDCP, both of the whole bearer. */
    private fun nrLayers(b: ByteArray, p: Int, at: Long): Boolean {
        nrLayers = layers(at, b.kbps(p + 32), b.kbps(p + 12), b.kbps(p + 36), b.kbps(p + 16), b.kbps(p + 40), b.kbps(p + 20), b.kbps(p + 28))
        return true
    }

    /** The MAC's bytes of a second, by technology: down, up. [nr]: NR's were counted. */
    private class Rates(val at: Long, val lteDown: Long, val lteUp: Long, val nr: Boolean, val nrDown: Long, val nrUp: Long)

    private var rates: Rates? = null

    /** One direction of a technology in a second: mean MCS of new blocks, resource blocks and error rate (%); null where nothing went. */
    private class Way(val mcs: Double?, val rbs: Double?, val bler: Double?)

    /** LTE's scheduling in the second of [rates]: the PCell's, but the MCS, which is of all carriers together. */
    private class LteAir(val at: Long, val down: Way, val up: Way, val cqi: Double?)

    private var lteAir: LteAir? = null

    /**
     * Events 3002 (LTE) and 9500 (with NR): a second's figures, while connected. [396] u32 LTE's bytes sent, [400] received, [812]
     * NR's sent, [816] received. The modem prints them beside it as "mac UlThrput", "DlThrput": × 8 / 1024.
     *
     * LTE's scheduling: [372] u32 blocks sent, [376] received, [404] CQI, [408] 32 counts of the blocks sent by MCS index, [536] of
     * those received, 60 a carrier (a sample, not all: the physical layer's last report, 60 ms), [664] resource blocks of the last grant, [668] of
     * the last assignment, [672] error rate sent, [676] received, %. The block size by MCS and resource blocks (TS 36.213 table
     * 7.1.7.2.1-1) gives the bytes counted. [316] and [320] u32 PDCP received and sent, kbit/s of 1024. The rest is not read.
     */
    private fun rates(b: ByteArray, e: Int, at: Long, nr: Boolean): Boolean {
        rates = Rates(at, b.u32(e + 400), b.u32(e + 396), nr, b.u32(e + 816), b.u32(e + 812))
        pdcp = if (nr) null else at to (b.kbps(e + 316) to b.kbps(e + 320))
        air.compare(at, nr = false, b.u32(e + 400))
        if (nr) air.compare(at, nr = true, b.u32(e + 816))
        fun way(blocks: Int, indices: Int, rbs: Int, bler: Int): Way {
            if (b.u32(e + blocks) == 0L) return Way(null, null, null)
            val counts = LongArray(MCS_NEW) { b.u32(e + indices + 4 * it) }
            val all = counts.sum()
            return Way(
                if (all > 0) counts.withIndex().sumOf { (i, n) -> i * n }.toDouble() / all else null,
                b.u32(e + rbs).takeIf { it in 1..MOST_RBS }?.toDouble(), b.u32(e + bler).takeIf { it <= 100 }?.toDouble(),
            )
        }
        lteAir = LteAir(at, way(376, 536, 668, 676), way(372, 408, 664, 672), b.u32(e + 404).takeIf { it in 1..15 }?.toDouble())
        return true
    }

    /** NR's scheduling, of the cell with this [key]. */
    private class NrAir(val at: Long, val key: Long, val down: Way, val up: Way)

    private var nrAir: NrAir? = null

    /**
     * The physical layer's report of the NR cell in use, every 2 s of a connection: [14] u16 PCI, [16] u32 NR-ARFCN of its SSB, [20] and [24] u32 the
     * middle of the carrier up and down, kHz, [28] u32 NR-ARFCN of point A down, [32] u8 MCS received, [44] u16 its error rate, %, [64] u8 MCS sent, [69] u8 its error rate. The same four numbers are in the answers to
     * AT+SPENGMD=0,14,1. It says no resource blocks: [40] and [88] are the bandwidth part's.
     */
    private fun nrScheduling(b: ByteArray, p: Int, at: Long): Boolean {
        fun way(mcs: Int, bler: Int) = Way(mcs.takeIf { it < 32 }?.toDouble(), null, bler.takeIf { it <= 100 }?.toDouble())
        val key = key(b.u32(p + 16).toInt(), b.u16(p + 14))
        val rbs = b.u16(p + 40)
        val spacing = nrSpacing(b.u32(p + 24), b.u32(p + 28).toInt(), rbs)
        nrPlaces[key] = NrPlace(nrArfcn(b.u32(p + 24)), nrArfcn(b.u32(p + 20)), spacing, spacing?.let { nrWidthMhz(1, it, rbs)?.takeIf { mhz -> nrMaxResourceBlocks(1, spacing, mhz) == rbs } })
        nrAir = NrAir(at, key, way(b.u8(p + 32), b.u16(p + 44)), way(b.u8(p + 64), b.u8(p + 69)))
        return true
    }

    /** Where an NR carrier lies: NR-ARFCN of its middle each way, its subcarrier spacing, kHz, and its width. */
    private class NrPlace(val down: Long?, val up: Long?, val scsKhz: Int?, val mhz: Int?)

    private val nrPlaces = HashMap<Long, NrPlace>()

    /** [nrAir] at [at] of [cell], each way only in a second with bytes: the report keeps its last figures. */
    private fun nrWays(cell: Level, at: Long): Pair<Way, Way>? {
        val air = nrAir?.takeIf { it.at in at - NR_AIR_MS..at && it.key == key(cell.channel, cell.pci) } ?: return null
        val counted = rates?.takeIf { it.nr && it.at in at - RATES_MS..at } ?: return null
        val none = Way(null, null, null)
        return (if (counted.nrDown > 0) air.down else none) to (if (counted.nrUp > 0) air.up else none)
    }

    /** The last second's rates, Mbit/s, of the technologies in use; null without a count in [RATES_MS]. */
    private fun totals(at: Long, lte: Boolean, nr: Boolean): SourceTotals? = rates?.takeIf { it.at in at - RATES_MS..at }?.let {
        fun mbps(bytes: Long, used: Boolean) = if (used) bytes * 8 / 1e6 else null
        SourceTotals(lteDown = mbps(it.lteDown, lte), lteUp = mbps(it.lteUp, lte), nrDown = mbps(it.nrDown, nr && it.nr), nrUp = mbps(it.nrUp, nr && it.nr)).orNone()
    }

    private fun threes(n: Int) = String.format(Locale.ROOT, "%03d", n)

    private fun network(mnc: Int, digits: Int) = if (digits == 3 || mnc > 99) threes(mnc) else String.format(Locale.ROOT, "%02d", mnc)

    private inline fun antennas(n: Int, level: (Int) -> Double?): List<Double?>? = List(n) { level(it) }.dropLastWhile { it == null }.ifEmpty { null }

    /** A level in 1/16 dB; null where there is no such antenna. */
    private fun ByteArray.antenna(at: Int): Double? = i16(at).takeIf { it != 0 && it != 0x7FFF }?.let { it / STEPS }

    // ── A reading ─────────────────────────────────────────────────────────

    /**
     * The SIM's cells at [at] (ms since 1970), of the technology whose serving cell was measured last; null when none was within [SERVING_MS]
     * before. Its figures go to [lines] by its slot.
     */
    fun reading(at: Long, lines: MutableMap<Int, String>): SimRadio? {
        fun fresh(level: Level?, ms: Long = SERVING_MS) = level?.takeIf { it.at in at - ms..at }
        val anchor = fresh(carriers[1])
        val alone = fresh(serving)?.takeIf { !it.leg }
        val old = gsm?.takeIf { it.at in at - SERVING_MS..at }
        val latest = maxOf(anchor?.at ?: 0, alone?.at ?: 0, old?.at ?: 0)
        return when {
            latest == 0L -> null
            latest == alone?.at -> nrSim(alone, at, lines)
            latest == anchor?.at -> lteSim(anchor, fresh(serving, LEG_MS)?.takeIf { it.leg }, at, lines)
            else -> old!!.let {
                val cell = RadioCell(
                    rat = Rat.GSM, role = CellRole.PRIMARY, mcc = it.mcc, mnc = it.mnc, tac = it.lac, cellId = it.id.toLong(), pci = it.bsic, arfcn = it.arfcn,
                    band = gsmBandForArfcn(it.arfcn), rssi = it.dbm,
                )
                val near = two.neighbours(at, it.arfcn).map { n -> RadioCell(rat = Rat.GSM, role = CellRole.NEIGHBOUR, pci = n.bsic, arfcn = n.arfcn, band = gsmBandForArfcn(n.arfcn), rssi = n.dbm) }
                val heard = minOf(at, log.written)
                val diag = DiagStats(windowMs = 1_000, carriers = emptyList(), gsm = two.gsm(heard, air.speech(at), air.speechGot(at)), gprs = two.gprs(heard, it.dbm), sparse = true)
                lines[slot] = diag.toJson().toString()
                SimRadio(subscriptionId = slot + 1, slot = slot, carrier = "", mode = NetworkMode.GSM, cells = listOf(cell) + near, diag = diag)
            }
        }
    }

    private fun lteSim(anchor: Level, leg: Level?, at: Long, lines: MutableMap<Int, String>): SimRadio {
        val told = lteAir?.takeIf { it.at in at - RATES_MS..at }
        val used = listOf(anchor) + carriers.filter { (number, level) -> number > 1 && level.at in at - LEG_MS..at }.values
        val traced = traced(at, lte = true, nr = leg != null).takeIf { used.size <= 2 }
        val name = lteNames[key(anchor.channel, anchor.pci)]
        val cells = ArrayList<RadioCell>()
        val stats = used.mapIndexed { i, level ->
            val band = (if (i == 0) name?.band else null) ?: lteBandForEarfcn(level.channel)
            val khz = if (i == 0) name?.khz else widths[key(level.channel, level.pci)]
            cells += RadioCell(
                rat = Rat.LTE, role = if (i == 0) CellRole.PRIMARY else CellRole.SECONDARY, mcc = name?.mcc, mnc = name?.mnc, tac = if (i == 0) name?.tac else null,
                cellId = if (i == 0) name?.id else null, pci = level.pci, arfcn = level.channel, band = band, bandwidthKhz = khz,
                rsrp = level.rsrp, rsrq = level.rsrq, rssi = level.rssi, sinr = level.sinr,
            )
            val down = told?.down?.takeIf { i == 0 }
            val up = told?.up?.takeIf { i == 0 }
            val got = traced?.get(if (i == 0) UnisocAir.LTE_DOWN else UnisocAir.LTE_DOWN_2)
            val lifted = traced?.get(UnisocAir.LTE_UP)?.takeIf { i == 0 }
            val sent = lifted?.takeIf { it.blocks > 0 }
            val state = reported.getOrNull(i)?.takeIf { it.at in at - REPORTED_MS..at }
            // The phone reports rank and CQI of an SCell only while it is activated: gone within a second after its last blocks.
            val active = i == 0 || state != null || (got?.blocks ?: 0) > 0
            // Two codewords are two layers or more: how many above two only the phone's own report limits.
            val ranks = got?.takeIf { it.count > 0 && (it.second == null || (state?.rank ?: 1) <= 2) }?.let { sum -> minOf(sum.second?.blocks ?: 0, sum.count).let { two -> listOf(sum.count - two.toLong(), two.toLong(), 0L, 0L) } }
            // Without its blocks a carrier has no count of its own: 0 because the model requires it, the rates are the technology's (totals).
            DiagCarrier(
                slot = i, earfcn = level.channel.toLong(), pci = level.pci, band = band, bandwidthMhz = khz?.let { it / 1_000.0 }, state = if (active) 2 else 1,
                rsrp = level.rsrp, rsrq = level.rsrq, sinr = level.sinr, transportBlocks = got?.blocks ?: 0, mbps = got?.mbps ?: 0.0, ulMbps = sent?.mbps,
                bler = if (got != null) got.bler else down?.bler, mcs = if (got != null) got.mcs else if (used.size == 1) down?.mcs else null,
                rbs = if (got != null) got.rbs else down?.rbs, modulation = got?.modulation, rank = ranks?.let { (one, two) -> if (two > one) 2 else 1 }, layers = ranks?.let { (one, two) -> (one + 2.0 * two) / (one + two) }, transmissionMode = got?.mode, txAntennas = null, rxAntennas = null,
                rsrpRx = level.rx, rsrqRx = level.rxSecond, ulRbs = if (traced != null) sent?.rbs else up?.rbs, ulMcs = up?.mcs?.takeIf { traced == null || sent != null }, ulBler = if (traced != null) sent?.bler else up?.bler,
                ulPower = lifted?.power, ulPucch = lifted?.control, ulModulation = sent?.modulation, ulMods = lifted?.let(::sentMods),
                mods = got?.mods?.toList(),
                cwMbps = got?.takeIf { it.blocks > 0 }?.let { listOf(it.firstMbps, it.second?.mbps ?: 0.0) }, cwMcs = got?.takeIf { it.blocks > 0 }?.let { listOf(it.firstMcs, it.second?.mcs) },
                cwModulation = got?.takeIf { it.blocks > 0 }?.let { listOf(it.firstModulation, it.second?.modulation) }, ranks = ranks, cqi0 = state?.cqi?.toDouble() ?: if (i == 0) told?.cqi else null, reportedRank = state?.rank,
                ulEarfcn = if (i == 0) name?.ulEarfcn?.toLong() else null,
            )
        }
        val serving = used.map { key(it.channel, it.pci) }.toSet()
        val near = lte.filter { (key, level) -> key !in serving && level.at in at - NEIGHBOUR_MS..at }.values.sortedByDescending { it.rsrp }
        near.mapTo(cells) {
            RadioCell(
                rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = it.pci, arfcn = it.channel, band = lteBandForEarfcn(it.channel), rsrp = it.rsrp, rsrq = it.rsrq, rssi = it.rssi,
            )
        }
        val nrCells = leg?.let { nrCells(it, CellRole.SECONDARY, at) }.orEmpty()
        cells += nrCells
        val diag = DiagStats(
            windowMs = 1_000, carriers = stats, nr = listOfNotNull(leg?.let { nrCarrier(it, at, traced) }), nrNeighbours = if (leg == null) null else nrNear(leg, at),
            lteNeighbours = near.map { DiagLteNeighbour(it.channel.toLong(), it.pci, it.rsrp, it.rsrq, it.sinr) },
            lteTimingAdvance = lteAdvance?.takeIf { it.pci == anchor.pci }?.steps, nrTimingAdvance = leg?.let(::advance),
            lteLayers = lteLayers?.takeIf { it.at in at - RATES_MS..at }?.rates?.copy(phyDown = traced?.let { it[UnisocAir.LTE_DOWN].mbps + it[UnisocAir.LTE_DOWN_2].mbps }), nrLayers = leg?.let { layersOf(at) },
            drx = drx.takeIf { leg != null }, nrRatesByCarrier = traced != null, lteDownCounted = traced != null, lteDownModsCounted = traced != null, lteUpCounted = traced != null,
            ratesMeasured = traced != null, sparse = true, totals = if (traced != null) null else totals(at, lte = true, nr = leg != null), rtpDown = rtpDown.stream(minOf(at, log.written)), rtpUp = rtpUp.stream(minOf(at, log.written)),
        )
        lines[slot] = diag.toJson().toString()
        val mode = if (leg != null) NetworkMode.NR_NSA else if (used.size > 1) NetworkMode.LTE_CA else NetworkMode.LTE
        return SimRadio(subscriptionId = slot + 1, slot = slot, carrier = "", mode = mode, cells = cells.ordered(), diag = diag)
    }

    private fun nrSim(cell: Level, at: Long, lines: MutableMap<Int, String>): SimRadio {
        val traced = traced(at, lte = false, nr = true)
        val diag = DiagStats(
            windowMs = 1_000, carriers = emptyList(), nr = listOf(nrCarrier(cell, at, traced)), nrNeighbours = nrNear(cell, at), nrTimingAdvance = advance(cell),
            nrLayers = layersOf(at), drx = drx, nrRatesByCarrier = traced != null, ratesMeasured = traced != null, sparse = true,
            totals = if (traced != null) null else totals(at, lte = false, nr = true), rtpDown = rtpDown.stream(minOf(at, log.written)), rtpUp = rtpUp.stream(minOf(at, log.written)),
        )
        lines[slot] = diag.toJson().toString()
        return SimRadio(subscriptionId = slot + 1, slot = slot, carrier = "", mode = NetworkMode.NR_SA, cells = nrCells(cell, CellRole.PRIMARY, at).ordered(), diag = diag)
    }

    /** [cell] in its [role] and its channel's neighbours. A leg has no NCI: LTE's cell adds it, and its SIB1 is not read. */
    private fun nrCells(cell: Level, role: CellRole, at: Long): List<RadioCell> {
        val name = nrNames[key(cell.channel, cell.pci)]
        val added = legs[key(cell.channel, cell.pci)]
        val network = name?.let { nrNetworks[it.nci] }
        val own = RadioCell(
            rat = Rat.NR, role = role, mcc = network?.network?.mcc, mnc = network?.network?.mnc, tac = network?.tac, cellId = name?.nci, pci = cell.pci,
            arfcn = cell.channel, band = name?.band ?: added?.band, bandwidthKhz = (name?.mhz ?: added?.widthMhz ?: nrPlaces[key(cell.channel, cell.pci)]?.mhz)?.let { it * 1_000 },
            rsrp = cell.rsrp, rsrq = cell.rsrq, sinr = cell.sinr, beam = cell.beam,
        )
        return listOf(own) + nr.values.filter { it.at in at - NEIGHBOUR_MS..at && it.channel == cell.channel && it.pci != cell.pci }.sortedByDescending { it.rsrp }.map {
            RadioCell(
                rat = Rat.NR, role = CellRole.NEIGHBOUR, pci = it.pci, arfcn = it.channel, band = own.band, rsrp = it.rsrp, rsrq = it.rsrq, sinr = it.sinr,
            )
        }
    }

    /** The blocks of the last second, where the modem's counters say they are all there. */
    private fun traced(at: Long, lte: Boolean, nr: Boolean): Array<UnisocAir.Sum>? =
        if ((lte && !air.agrees(false, log.firmware)) || (nr && !air.agrees(true, log.firmware))) null else air.second(at)

    /** Blocks sent by modulation as the carriers have them: BPSK first, which LTE has none of. */
    private fun sentMods(sum: UnisocAir.Sum): List<Long> = listOf(0L) + sum.mods.toList()

    private fun layersOf(at: Long): NrLayerRates? = nrLayers?.takeIf { it.at in at - NR_LAYERS_MS..at }?.rates

    /** The timing advance of the last random access, while it is of [cell]: the first NR cell measured after it. */
    private fun advance(cell: Level): Int? {
        val last = nrAdvance ?: return null
        val key = key(cell.channel, cell.pci)
        if (last.key == null && cell.at >= last.at) last.key = key
        return if (last.key == key) last.steps else null
    }

    private fun nrCarrier(cell: Level, at: Long, traced: Array<UnisocAir.Sum>?): DiagNrCarrier {
        val (down, up) = nrWays(cell, at) ?: (null to null)
        val got = traced?.get(UnisocAir.NR_DOWN)
        val lifted = traced?.get(UnisocAir.NR_UP)
        val sent = lifted?.takeIf { it.blocks > 0 }
        val state = air.report?.takeIf { traced != null && it.at in at - NR_AIR_MS..at }
        val counted = rates?.takeIf { traced != null && it.nr && it.at in at - RATES_MS..at }
        val name = nrNames[key(cell.channel, cell.pci)]
        val added = legs[key(cell.channel, cell.pci)]
        val place = nrPlaces[key(cell.channel, cell.pci)]
        return DiagNrCarrier(
            cc = 0, pcell = true, pci = cell.pci, arfcn = cell.channel.toLong(), dlArfcn = place?.down, ulArfcn = place?.up, band = name?.band ?: added?.band,
            bandwidthMhz = name?.mhz ?: added?.widthMhz ?: place?.mhz, scsKhz = name?.let { cellSpacing[it.nci] } ?: legSpacing[key(cell.channel, cell.pci)] ?: place?.scsKhz,
            maxLayers = null, rsrp = cell.rsrp, rsrq = cell.rsrq, sinr = cell.sinr, cqi = state?.cqi, ri = state?.rank, transportBlocks = got?.blocks ?: 0,
            mbps = got?.mbps ?: 0.0, ulMbps = sent?.mbps, bler = down?.bler, mcs = if (got != null) got.mcs else down?.mcs, rbs = got?.rbs, layers = got?.layers,
            modulation = got?.modulation, rxAntennas = null, rsrpRx = cell.rx, sinrRx = cell.rxSecond, ulRbs = sent?.rbs, ulMcs = if (traced != null) sent?.mcs else up?.mcs,
            ulBler = up?.bler, ulPower = lifted?.power, ulPucch = lifted?.control, ulHeadroom = lifted?.headroom?.toDouble(),
            ulModulation = sent?.modulation, ulMods = lifted?.let(::sentMods), mods = got?.mods?.toList(), dlGrants = got?.count?.toDouble(), ulGrants = lifted?.count?.toDouble(), ssb = cell.beam,
            ulMacMbps = counted?.let { it.nrUp * 8 / 1e6 }, ulPhyMbps = sent?.mbps, dlPhyMbps = got?.mbps, dlMacMbps = counted?.let { it.nrDown * 8 / 1e6 },
        )
    }

    private fun nrNear(cell: Level, at: Long): List<DiagNrNeighbour> =
        beams.values.filter { it.at in at - NEIGHBOUR_MS..at && it.channel == cell.channel && it.pci != cell.pci }.sortedByDescending { it.rsrp }
            .map { DiagNrNeighbour(it.channel.toLong(), it.pci, it.beam, it.rsrp, it.rsrq, it.sinr) }

    companion object {
        /** NR-ARFCN of [khz] (TS 38.104 5.4.2.1); null off the global raster and above 24.25 GHz, where no such phone goes. */
        fun nrArfcn(khz: Long): Long? = when {
            khz in 400_000 until 3_000_000 && khz % 5 == 0L -> khz / 5
            khz in 3_000_000..24_250_000 && khz % 15 == 0L -> 600_000 + (khz - 3_000_000) / 15
            else -> null
        }

        /**
         * Subcarrier spacing, kHz, of a carrier of [rbs] resource blocks with its [middle], kHz: half of them lie between it and [pointA], an NR-ARFCN.
         * Null when that gives no spacing: the carrier begins elsewhere.
         */
        fun nrSpacing(middle: Long, pointA: Int, rbs: Int): Int? {
            if (rbs !in 1..275 || pointA !in 1..2_016_666) return null
            val from = if (pointA < 600_000) pointA * 5L else 3_000_000 + (pointA - 600_000) * 15L
            return listOf(15, 30, 60).firstOrNull { middle - from == 6L * rbs * it }
        }

        /** Two reports of the physical layer, and one missed. */
        private const val NR_AIR_MS = 5_000L

        /** NR's rates by layer come every 2 s. */
        private const val NR_LAYERS_MS = 4_500L
        /** Where the PCell's rank stands in the report, and the SCell's. */
        private val REPORTED = intArrayOf(24, 456)
        /** The phone reports every 80 to 160 ms while it is connected and awake. */
        private const val REPORTED_MS = 2_000L
        private const val MOST_KBPS = 20_000_000L

        private const val MOST_TRIES = 16
        /** RRC's request goes 15 ms before the access is over, a handover's command up to 50 ms. */
        private const val ASKED_MS = 300L
        /** The physical layer's points come within half a second of the stack's signal, RRC's answer within 100 ms. */
        private const val WAIT_MS = 1_200L
        private val NR_REASONS = listOf(RachReason.CONNECTION_REQUEST, RachReason.RESUME, RachReason.RADIO_LINK_FAILURE, RachReason.ON_DEMAND_SI)
        /** As [RachReason.ofNr] reads them. */
        private val NR_CODES = mapOf(RachReason.CONNECTION_REQUEST to 0, RachReason.RADIO_LINK_FAILURE to 1, RachReason.HANDOVER to 2, RachReason.ON_DEMAND_SI to 7, RachReason.RESUME to 8)

        /** MCS indices of new blocks: the last three of the 32 are retransmissions'. */
        private const val MCS_NEW = 29
        private const val MOST_RBS = 110L
        const val SIGNAL_HEAD = 56

        /** Signals read: module << 16 | code. */
        private const val LTE_SERVING = 0xFC002A
        private const val LTE_CHANNEL = 0xFC000F
        private const val LTE_OTHERS = 0xFC000A
        const val LTE_EVENT = 0x456802
        private const val NR_CHANNEL = 0xF90199
        private const val NR_SERVING = 0xF90288
        const val NR_SCHEDULING = 0xF901AF
        const val NR_LAYERS = 0xF9027F
        const val NR_EVENT = 0x45680A
        const val LTE_LAYERS = 0xFC028F
        const val LTE_REPORT = 0xFC000B
        const val LTE_ACCESS = 0xFC0210
        /** 2G's module. */
        const val GSM = 0xA8
        private const val GSM_EVENT = 0xA86804
        const val GSM_BROADCAST = 0xA80005
        private const val GSM_SACCH = 0xA80004
        const val SIP_SENT = 0xFA0003
        const val SIP_GOT = 0xFA0004
        private const val SIP_HEAD = 32
        /** A status line, or a request line (RFC 3261 §7). */
        private val SIP_LINE = Regex("^(SIP/2\\.0 |[A-Z]+ [^ \\r\\n]+ SIP/2\\.0\\r?\\n)")


        /**
         * The RRC messages' signals, a logical channel each, to the app's channel numbers ([MtkSignal]). NR's PCCH,
         * 0xF90003 by the order of the others, is not taken: that is a guess.
         */
        private val LTE_RRC = mapOf(0xFC0002 to 700, 0xFC0003 to 701, 0xFC0004 to 704, 0xFC0005 to 702, 0xFC0006 to 703, 0xFC0007 to 705, 0xFC0008 to 706)
        private val NR_RRC = mapOf(0xF90001 to 1300, 0xF90002 to 1310, 0xF90004 to 1312, 0xF90005 to 1301, 0xF90006 to 1313, 0xF90007 to 1302)
        private const val GSM_RR = 501
        private const val MIB_BYTES = 3
        private const val ATTACHED = 0x28

        /** The NAS modules. 2G's (and 3G's) are the mobility one, then the uplink of the packet one, whose downlink the first has too. */
        private const val EMM = 0xA4
        private const val ESM = 0xA7
        private const val MM5G = 0xC9
        private const val SM5G = 0xC6
        private val NAS = setOf(EMM, ESM, MM5G, SM5G, 0x33, 0x55)
        /** Call control, mobility, GPRS mobility, SMS, session management, supplementary services (TS 24.007 §11.2.3.1.1). */
        private val OLD_NAS = setOf(3, 5, 8, 9, 10, 11)
        /** The sender of 2G's uplink NAS, and of the broadcast blocks from layer 1. */
        private val GSM_NAS_TASKS = 0x09..0x0A
        /** The task of 2G's stack, by SIM. */
        private val GSM_STACK = 0x2F..0x30
        const val GSM_LAYER1 = 0x5B
        private const val GSM_FRAME = 23

        const val EVENT_HEAD = 24
        /** As much of a second's figures as is read. */
        private const val RATES = 820
        private const val CARRIERS = 16
        private const val CARRIER = 56
        private const val ENTRY = 32
        private const val ENTRIES = 16 * ENTRY
        private const val STEPS = 16.0
        private const val MAX_EARFCN = 262_143L
        private val RSRP = -156.0..-31.0
        /** The most a phone is made to receive, dBm (TS 36.101 7.4.1). */
        private const val MAX_INPUT = -25.0
        private const val LOUD_NEIGHBOUR = -45.0
        private const val FALSE_JUMP = 20.0
        /** Above the last value there is (TS 36.133 table 9.1.7-1). */
        private const val LTE_RSRQ_MOST = 3.0
        private val RSRQ = -43.0..20.0

        /** Channel widths by their resource blocks (TS 36.101 table 5.6-1). */
        private val LTE_KHZ = mapOf(6 to 1_400, 15 to 3_000, 25 to 5_000, 50 to 10_000, 75 to 15_000, 100 to 20_000)

        /**
         * How long a measurement stands. The serving cell is measured every 0.3–1.3 s, an SCell and an NR leg every
         * 0.3–0.7 s; the other channels in turn, each again within 10 s.
         */
        private const val SERVING_MS = 5_000L
        private const val LEG_MS = 2_000L
        private const val NEIGHBOUR_MS = 10_000L
        /** The counts come once a second. */
        private const val RATES_MS = 2_500L
    }
}

private fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF

private fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)

private fun ByteArray.i16(at: Int): Int = u16(at).toShort().toInt()

/** Big-endian, as in an IP packet. */
private fun ByteArray.be16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)

private fun ByteArray.u32(at: Int): Long = (u16(at).toLong() or (u16(at + 2).toLong() shl 16))
