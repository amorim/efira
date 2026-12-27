package com.efira.app.modem.shizuku

import com.efira.app.modem.CallLink
import com.efira.app.modem.CallState
import com.efira.app.modem.EventTracker
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Reading
import com.efira.app.modem.RtpStream
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.VolteTracker
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.L3Stream
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.toJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Samsung's IMS lines as `logcat -v epoch` gives them, without the number called. */
class SamsungCallLogTest {
    private val log = SamsungCallLog()
    private var numbers = 0L

    private fun at(ms: Long) = "         ${ms / 1_000}.${"%03d".format(ms % 1_000)}  5150  2730 I "
    private fun state(state: String, codec: String) =
        assertTrue(log.onLine(at(T) + "ImsCallSessionEventHandler: onImsCallEventHandler, CallStateEvent [sessionId=18, state=$state, peer=xxxxx, Params=CallParams [mAudioCodec=$codec, mNumberPlus=null]]"))

    private fun sip(ms: Long, text: String) = log.sip(at(ms) + "SIPMSG[1,2]: $text", since = T) { ++numbers }
    private fun message(ms: Long, text: String) = QcDecode.log(sip(ms, text)!!, L3Stream()) as L3Message

    /** A second and a half of speech each way, the seventh packet received lost. */
    private fun speak(from: Long = T, payload: Int = 32) {
        log.onLine(at(from) + "SAE     : [SAE] SAE_SetSendCodec : ch(8), name(AMR-NB), bitrate(12200), dtx(1), freq(8000), ptime(20), maxptime(20), type(118), bFixedRate(0), rx_type(118)")
        log.onLine(at(from) + "SAE     : [SAE] SAE_SetDTMF_PT (ch=8, type=110, rx_type=110)")
        for (i in 0 until 75) {
            val ms = from + 20 * i
            if (i != 6) assertTrue(log.onLine(at(ms) + "SAE     : [SAE] ProcessRTPPacket (ch: 8) marker2 =  0, payload_len = $payload, payload_type = 118, ssrc = 0xc0092e01, seq_num = ${10 + i}, ts = ${7200 + 160 * i}, , b_padding = 0"))
            assertTrue(log.onLine(at(ms) + "SAE     : [SAE] SendAudio (ch: 8) Packet Sent[44] : marker =  0, payload_len = $payload, payload_type = 118, ssrc = 0xb2610951, seq_num = ${65_500 + i and 0xFFFF}, ts = ${3_579_476_947 + 160 * i}"))
        }
    }

    private fun reading(diag: DiagStats? = null, json: String? = null, source: SourceKind = SourceKind.QUALCOMM) = Reading.Cells(
        RadioSnapshot(source, T, listOf(SimRadio(1, 0, "", NetworkMode.LTE, emptyList()), SimRadio(2, 1, "", NetworkMode.NR_SA, emptyList(), diag = diag))),
        stats = json?.let { mapOf(1 to it) }.orEmpty(),
    )

    private fun Reading.Cells.call() = snapshot.sims[1].diag

    @Test
    fun aSipLineIsItsFirstLineAndCseq() {
        val response = message(T, "[<--] SIP/2.0 183 Session Progress [CSeq: 1 INVITE]")
        assertEquals(listOf(L3Layer.SIP, 2, false, "183 Session Progress", "INVITE", T), listOf(response.layer, response.sim, response.uplink, response.name, response.detail, response.at))
        val request = message(T, "[-->] PRACK sip:x@host;yop=00.00;x-afi=004 SIP/2.0 [CSeq: 2 PRACK]")
        assertEquals(listOf("PRACK", true), listOf(request.name, request.uplink))
        assertEquals("PRACK sip:x@host;yop=00.00;x-afi=004 SIP/2.0\r\nCSeq: 2 PRACK\r\n\r\n", String(request.pdu))
        assertNull(log.sip(at(T) + "RegiMgr<1>: SIPMSG", since = T) { ++numbers })
        // The last line from before the log was followed.
        assertNull(sip(T - 1, "[-->] BYE sip:x@host SIP/2.0 [CSeq: 3 BYE]"))
        assertEquals(2, numbers)
    }

    @Test
    fun aCallIsFollowedWithoutItsCallId() {
        val calls = VolteTracker()
        fun on(ms: Long, text: String) = calls.on(message(T + ms, text)).let { calls.of(1) }
        assertNull(on(0, "[<--] SIP/2.0 200 OK [CSeq: 9 BYE]"))
        assertEquals(CallState.CALLING, on(1, "[-->] INVITE sip:x@host SIP/2.0 [CSeq: 1 INVITE]")!!.state)
        assertEquals(CallState.RINGING, on(2, "[<--] SIP/2.0 180 Ringing [CSeq: 1 INVITE]")!!.state)
        on(3, "[<--] SIP/2.0 200 OK [CSeq: 1 INVITE]")
        on(4, "[-->] ACK sip:x@host SIP/2.0 [CSeq: 1 ACK]")
        // A change of the call, from either side.
        on(5, "[<--] INVITE sip:y@host SIP/2.0 [CSeq: 7 INVITE]")
        val up = on(6, "[-->] INVITE sip:x@host SIP/2.0 [CSeq: 3 INVITE]")!!
        assertEquals(listOf(CallState.CONNECTED, T + 1, null), listOf(up.state, up.startedAt, up.callId))
        on(7, "[-->] BYE sip:x@host SIP/2.0 [CSeq: 4 BYE]")
        val over = on(8, "[<--] SIP/2.0 200 OK [CSeq: 4 BYE]")!!
        assertEquals(listOf(CallState.ENDED, "BYE", "200 OK"), listOf(over.state, over.request, over.response))
        // The next call, and one whose end was missed.
        assertEquals(T + 9, on(9, "[-->] INVITE sip:x@host SIP/2.0 [CSeq: 1 INVITE]")!!.startedAt)
        on(10, "[<--] SIP/2.0 200 OK [CSeq: 1 INVITE]")
        assertEquals(CallState.CALLING, on(11, "[-->] INVITE sip:z@host SIP/2.0 [CSeq: 1 INVITE]")!!.state)
    }

    @Test
    fun itsEventsAreACalls() {
        val events = EventTracker { null }
        fun on(text: String) = events.on(message(T, text)).map { it.title }
        events.serving(1, nr = true)
        // Whether it registers or deregisters the line does not say.
        assertEquals(emptyList<String>(), on("[-->] REGISTER sip:host SIP/2.0 [CSeq: 4 REGISTER]") + on("[<--] SIP/2.0 200 OK [CSeq: 4 REGISTER]"))
        assertEquals(listOf("Outgoing_Call_Attempt"), on("[-->] INVITE sip:x@host SIP/2.0 [CSeq: 1 INVITE]"))
        assertEquals(listOf("Outgoing_Call_Setup"), on("[<--] SIP/2.0 183 Session Progress [CSeq: 1 INVITE]"))
        assertEquals(listOf("Outgoing_Call_Alerting"), on("[<--] SIP/2.0 180 Ringing [CSeq: 1 INVITE]"))
        assertEquals(listOf("Outgoing_Call_Connected"), on("[<--] SIP/2.0 200 OK [CSeq: 1 INVITE]"))
        assertEquals(listOf("Outgoing_Call_Complete"), on("[-->] BYE sip:x@host SIP/2.0 [CSeq: 3 BYE]"))
    }

    @Test
    fun theSoundOfAWifiCallIsCountedFromTheEnginesLines() {
        state("ESTABLISHED", "AMR-NB")
        speak()
        val told = log.apply(reading(DiagStats(1_000, emptyList()), """{"ms":1000,"carriers":[],"nr":[],"rohc":[5,5]}"""), setOf(1), now = T + 1_490)
        val call = told.call()!!
        assertEquals("c0092e01 74 1 32 118 8000", call.rtpDown!!.let { "${it.ssrc.toString(16)} ${it.total} ${it.totalLost} ${it.payloadBytes} ${it.payloadType} ${it.clockHz}" })
        assertEquals(0.0, call.rtpDown!!.jitterMs, 0.01)
        assertEquals(50, call.rtpDown!!.packets)
        assertEquals("b2610951 75 0", call.rtpUp!!.let { "${it.ssrc.toString(16)} ${it.total} ${it.totalLost}" })
        assertEquals(SpeechCodecs("AMR 12.20", "AMR 12.20"), call.speech)
        // In the log beside the modem's figures, in place of what those had of a call.
        val kept = JSONObject(told.stats.getValue(1))
        assertEquals(listOf(true, false, 74), listOf(kept.has("nr"), kept.has("rohc"), DiagStats.parse(kept).rtpDown!!.total!!.toInt()))
        // The call is over: nothing is left of it.
        log.onLine(at(T + 1_500) + "SAE     : [SAE] SAE_StopFDSR (ch=8), m_iFRMStatus = 1")
        state("ENDED", "AMR-NB")
        assertFalse(log.known)
        val after = reading()
        assertSame(after, log.apply(after, setOf(1), now = T + 1_600))
    }

    @Test
    fun ofACellularCallTheModemsFiguresStay() {
        val rtp = RtpStream(1_000, 50, 1_550, 0, 0, -1, -1, 10.2, 8_000, 451, 0)
        val own = DiagStats(1_000, emptyList(), rtpDown = rtp, speech = SpeechCodecs("AMR 12.20", "AMR 12.20"), callLink = CallLink(null, 5.0, 5.0))
        state("CALLING", "EVS-SWB")
        assertFalse(log.known)
        state("ESTABLISHED", "AMR-NB")
        val told = log.apply(reading(own, own.toJson().toString()), setOf(1), now = T)
        assertEquals(own.copy(callLink = CallLink(null, 5.0, 5.0, outgoing = true)), told.call())
        // Without any of the modem's: the codec the state names.
        assertEquals(SpeechCodecs("AMR", "AMR"), log.apply(reading(), setOf(1), now = T).call()!!.speech)
    }

    @Test
    fun theSimIsTheOneInACallElseThatOfTheDialog() {
        state("ESTABLISHED", "AMR-WB")
        val none = reading()
        assertSame(none, log.apply(none, emptySet(), now = T))
        sip(T, "[<--] SIP/2.0 180 Ringing [CSeq: 1 INVITE]")
        assertEquals(SpeechCodecs("AMR-WB", "AMR-WB"), log.apply(none, emptySet(), now = T).call()!!.speech)
    }

    @Test
    fun anEventNamesTheTechnologyOfTheCellInUseOrNone() {
        fun attempt(set: EventTracker.() -> Unit) =
            EventTracker { null }.apply(set).on(message(T, "[-->] INVITE sip:x@host SIP/2.0 [CSeq: 1 INVITE]")).single().detail
        assertEquals("VoNR", attempt { serving(1, nr = true) })
        assertEquals("VoLTE", attempt { serving(1, nr = false) })
        // The other SIM's cell says nothing of this one.
        assertNull(attempt { serving(0, nr = true) })
        // It is named once it is known.
        val events = EventTracker { null }
        events.on(message(T, "[-->] INVITE sip:x@host SIP/2.0 [CSeq: 1 INVITE]"))
        events.serving(1, nr = true)
        assertEquals("VoNR", events.on(message(T, "[<--] SIP/2.0 180 Ringing [CSeq: 1 INVITE]")).single().detail)
    }

    @Test
    fun onlyTheCallsLinesHaveATime() {
        assertEquals(T, SamsungCallLog.timeOf(at(T) + "SAE     : [SAE] SAE_StopFDSR (ch=8), m_iFRMStatus = 1"))
        assertEquals(T, SamsungCallLog.timeOf(at(T) + "SAEInterface: SetCodecInfo(): DTXEnable=1, hf_only=0"))
        assertEquals(T + 7, SamsungCallLog.timeOf(at(T + 7) + "ImsCallSessionEventHandler: onImsCallEventHandler, CallStateEvent [sessionId=1, state=ENDED"))
        assertNull(SamsungCallLog.timeOf(at(T) + "RILJ    : [UNSL]< UNSOL_SIGNAL_STRENGTH SAE [PHONE1]"))
    }

    private companion object {
        const val T = 1_800_000_000_000L
    }
}
