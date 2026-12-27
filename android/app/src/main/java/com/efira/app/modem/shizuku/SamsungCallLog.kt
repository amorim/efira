package com.efira.app.modem.shizuku

import com.efira.app.modem.CallLink
import com.efira.app.modem.Reading
import com.efira.app.modem.RtpStream
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.toJson
import com.efira.app.modem.speechBySize
import com.efira.app.modem.unisoc.RtpCount
import com.efira.app.modem.withEvsBand
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * An IMS call from the main log of a Samsung, whose IMS service runs beside the modem: what the modem's own log lacks.
 *  - Each state of the call with its codec: `ImsCallSessionEventHandler: onImsCallEventHandler, CallStateEvent
 *    [sessionId=7, state=ESTABLISHED, … mAudioCodec=AMR-WB, …`. Until a call has sound the codec there is the offered
 *    one. The line names no SIM.
 *  - Each SIP message by its first line and CSeq: `SIPMSG[1,2]: [<--] SIP/2.0 180 Ringing [CSeq: 1 INVITE]`, the first
 *    number the SIM's slot. No headers and no body: no Call-ID, no SDP.
 *  - Over Wi-Fi the phone's own engine carries the sound, and writes each RTP packet ([Media]). On a cellular call the
 *    modem carries it, and the engine is silent.
 *
 * [onLine] and [sip] run on the threads of the logs they read.
 */
internal class SamsungCallLog {
    private class Call(val codec: String?, val outgoing: Boolean, val sound: Boolean)

    /** By session id. */
    private val calls = ConcurrentHashMap<Int, Call>()

    /** The SIM slot of the last call dialog in SIP. */
    @Volatile
    private var dialog: Int? = null

    private val media = Media()

    /** Whether [line] was a call's state or the sound engine's. */
    fun onLine(line: String): Boolean = if (NAME in line) state(line) else media.onLine(line)

    private fun state(line: String): Boolean {
        val match = STATE.find(line) ?: return false
        val session = match.groupValues[1].toIntOrNull() ?: return false
        val state = match.groupValues[2]
        val before = calls[session]
        if (state.startsWith("END") || state == "ERROR" || state == "IDLE") calls.remove(session)
        else calls[session] = Call(
            codec = CODEC.find(line, match.range.last)?.groupValues?.get(1)?.let { if (it == "AMR-NB") "AMR" else it },
            outgoing = before?.outgoing == true || state == "CALLING",
            sound = before?.sound == true || state == "EARLY_MEDIA_START" || state == "ESTABLISHED",
        )
        return true
    }

    /**
     * The SIP message [line] names, as a log of SIP with what is known of it: its first line and CSeq. Null for another
     * line, and for one from before [since]: a log followed anew begins with its last line, however old.
     */
    fun sip(line: String, since: Long, number: () -> Long): QcLogRaw? {
        val (seconds, millis, phone, way, first, cseq) = (SIP.find(line) ?: return null).destructured
        val slot = phone.toInt()
        val at = (seconds.toLongOrNull() ?: return null) * 1_000 + millis.toInt()
        if (at < since) return null
        if (cseq.endsWith(" INVITE")) dialog = slot
        return L3.sipLog(number(), at, slot + 1, sent = way == "-->", text = "$first\r\nCSeq: $cseq\r\n\r\n".toByteArray())
    }

    /** The log is read anew: whether a call ended meanwhile is not known. */
    fun clear() {
        calls.clear()
        media.clear()
    }

    /** A call with sound is on. */
    val known: Boolean get() = calls.values.any { it.sound } || media.on

    /**
     * [reading], made at [now], with the call on its SIM, one of [calling] (empty if the phone doesn't tell which). What
     * the reading has of the call stays, but for the sound of one the phone's own engine carries: the modem has none of
     * that.
     */
    fun apply(reading: Reading.Cells, calling: Set<Int>, now: Long = System.currentTimeMillis()): Reading.Cells {
        val on = calls.values.filter { it.sound }
        val down = media.down(now)
        val up = media.up(now)
        if (on.isEmpty() && down == null && up == null) return reading
        val sims = reading.snapshot.sims
        val slot = calling.singleOrNull() ?: dialog ?: sims.singleOrNull()?.slot ?: return reading
        val sim = sims.firstOrNull { it.slot == slot } ?: return reading
        val own = sim.diag ?: DiagStats(1_000L, emptyList(), ratesMeasured = false)
        // Of two calls, one held, the codec is told only if it is the same.
        val codec = on.map { it.codec }.distinct().singleOrNull()
        val here = down != null || up != null
        val link = own.callLink.takeUnless { here }
        val outgoing = link?.outgoing ?: true.takeIf { on.isNotEmpty() && on.all { it.outgoing } }
        val told = own.copy(
            rtpDown = if (here) down else own.rtpDown,
            rtpUp = if (here) up else own.rtpUp,
            speech = if (here) SpeechCodecs(media.codec(down, codec), media.codec(up, codec)) else own.speech ?: SpeechCodecs(codec, codec),
            callLink = if (outgoing == link?.outgoing) link else (link ?: CallLink(null, null, null)).copy(outgoing = outgoing),
        )
        if (told == own) return reading
        return reading.copy(
            snapshot = reading.snapshot.copy(sims = sims.map { if (it === sim) sim.copy(diag = told) else it }),
            stats = if (reading.raw != null || reading.sdm != null) reading.stats else reading.stats + (slot to kept(reading.stats[slot], told)),
        )
    }

    /** The statistics [json] the reading came with, the call's of [told] in place of its own; all of [told] without any. */
    private fun kept(json: String?, told: DiagStats): String {
        val all = told.toJson()
        val own = json?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return all.toString()
        for (key in CALL_KEYS) if (all.has(key)) own.put(key, all.get(key)) else own.remove(key)
        return own.toString()
    }

    /**
     * The sound of a call over Wi-Fi, by the engine's lines (tag SAE): the codec it was set to, `ProcessRTPPacket` for
     * each packet received and `SendAudio` for each sent, with payload length and type, SSRC, sequence number and time
     * stamp. Loss and jitter are counted from those ([RtpCount]).
     */
    private class Media {
        private val received = RtpCount()
        private val sent = RtpCount()
        private var codec: String? = null
        private var headerFull = false

        /** Payload types of telephone events, whose time stamps are the speech's and whose packets are not. */
        private var events = emptySet<Int>()

        @Volatile
        var on = false
            private set

        @Synchronized
        fun onLine(line: String): Boolean {
            if (TAG !in line) return false
            val way = when {
                "ProcessRTPPacket" in line -> received
                "SendAudio" in line -> sent
                else -> return setting(line)
            }
            val at = made(line) ?: return false
            val (bytes, type, ssrc, number, stamp) = (PACKET.find(line) ?: return false).destructured
            on = true
            way.take(ssrc.toLong(16), number.toIntOrNull() ?: return false, stamp.toLongOrNull() ?: return false, type.toInt(), bytes.toInt(), at) {
                if (it in events) 0 else clock(codec)
            }
            return true
        }

        private fun setting(line: String): Boolean {
            SET_CODEC.find(line)?.let {
                codec = if (it.groupValues[1] == "AMR-NB") "AMR" else it.groupValues[1]
                return true
            }
            HEADER_FULL.find(line)?.let {
                headerFull = it.groupValues[1] == "1"
                return true
            }
            SET_EVENTS.find(line)?.let { match ->
                events = match.groupValues.drop(1).mapNotNull(String::toIntOrNull).toSet()
                return true
            }
            if (STOPPED !in line) return false
            clear()
            return true
        }

        @Synchronized
        fun down(now: Long): RtpStream? = if (on) received.stream(now) else null

        @Synchronized
        fun up(now: Long): RtpStream? = if (on) sent.stream(now) else null

        /** The codec of [stream] with the rate its packets' size gives; [offered]: the one the call's state names, with an EVS's bandwidth. */
        @Synchronized
        fun codec(stream: RtpStream?, offered: String?): String? {
            val name = codec ?: offered?.let { if (it.startsWith("EVS")) "EVS" else it } ?: return null
            val sized = stream?.speechBytes?.let { speechBySize(name, it, headerFull) } ?: name
            return withEvsBand(sized, offered?.takeIf { it.startsWith("EVS-") }?.let { EVS_BANDS[it.removePrefix("EVS-")] })
        }

        @Synchronized
        fun clear() {
            on = false
            received.clear()
            sent.clear()
            codec = null
            headerFull = false
            events = emptySet()
        }

        private companion object {
            /** The RTP clock: RFC 4867 (AMR, AMR-WB), TS 26.445 annex A (EVS, 16 kHz whatever its bandwidth). */
            fun clock(codec: String?): Int? = when (codec) {
                "AMR" -> 8_000
                "AMR-WB", "EVS" -> 16_000
                else -> null
            }

            val EVS_BANDS = mapOf("NB" to 8_000, "WB" to 16_000, "SWB" to 32_000, "FB" to 48_000)
            val PACKET = Regex("""payload_len = (\d{1,5}), payload_type = (\d{1,3}), ssrc = 0x([0-9a-fA-F]{1,8}), seq_num = (\d+), ts = (\d+)""")
            val SET_CODEC = Regex("""SAE_SetSendCodec : ch\(\d+\), name\((AMR-NB|AMR-WB|EVS)[^)]*\)""")
            val SET_EVENTS = Regex("""SAE_SetDTMF_PT \(ch=\d+, type=(\d+), rx_type=(\d+)\)""")
            val HEADER_FULL = Regex("""SetCodecInfo\(\):.*\bhf_only=(\d)""")
            const val STOPPED = "SAE_StopFDSR (ch="
        }
    }

    companion object {
        /** The log tag of a call's states, in every such line. */
        const val NAME = "ImsCallSessionEventHandler"

        /** The sound engine's log tags. */
        val ENGINE = listOf("SAE", "SAEInterface")

        /** The process whose log has SIP: `logcat` can't be asked for the tag, which has a comma in it. */
        const val IMS_SERVICE = "com.sec.imsservice"
        const val SIP_NAME = "SIPMSG["

        /** The sound engine's lines: both its tags begin so. */
        private const val TAG = " I SAE"
        private val AT = Regex("""^\s*(\d{1,12})\.(\d{3})\s""")

        private fun made(line: String): Long? = AT.find(line)?.let { it.groupValues[1].toLong() * 1_000 + it.groupValues[2].toInt() }

        /** When [line] was written, if it is one [onLine] reads. */
        fun timeOf(line: String): Long? = if (NAME in line || TAG in line) made(line) else null

        private val STATE = Regex("""\bCallStateEvent \[sessionId=(\d+), state=(\w+)""")
        private val CODEC = Regex("""\bmAudioCodec=(EVS-(?:NB|WB|SWB|FB)|AMR-(?:NB|WB))\b""")
        private val SIP = Regex("""^\s*(\d{1,12})\.(\d{3})\s.*?\bSIPMSG\[([01]),-?\d+]\s*:\s*\[(<--|-->)]\s*(\S.*?)\s*\[CSeq:\s*(\d+ [A-Z]+)]\s*$""")

        /** The call's part of the statistics ([toJson]). */
        private val CALL_KEYS = listOf("rtp_down", "rtp_up", "speech", "rtt", "rtp_rat", "call_out", "rohc")
    }
}
