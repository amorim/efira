package com.efira.app.modem

import com.efira.app.modem.qc.DiagStats
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a call runs over: the modem's RTP tag, the SIP access, Android's registration, the serving cell, in that order. */
class CallTechnologyTest {
    private var number = 0L

    private fun sip(text: String, up: Boolean?) = L3Message(++number, 5_000, 1, L3Layer.SIP, up, null, SipText(text).name, null, null, null, text.toByteArray())

    private fun message(first: String, id: String, cseq: String, access: String?) =
        "$first\r\nCall-ID: $id\r\nCSeq: $cseq\r\n" + (access?.let { "P-Access-Network-Info: $it\r\n" } ?: "") + "\r\n"

    @Test
    fun theModemsTagThenSipThenAndroidThenTheCell() {
        assertEquals(ImsVoice.WIFI, callTechnology(ImsVoice.WIFI, ImsVoice.LTE, null, nr = false))
        assertEquals(ImsVoice.WIFI, callTechnology(null, ImsVoice.WIFI, ImsVoice.LTE, nr = true))
        assertEquals(ImsVoice.NR, callTechnology(null, ImsVoice.NR, null, nr = false))
        assertEquals(ImsVoice.WIFI, callTechnology(null, null, ImsVoice.WIFI, nr = true))
        assertEquals(ImsVoice.CROSS_SIM, callTechnology(null, null, ImsVoice.CROSS_SIM, nr = false))
        // Android's LTE or NR is not taken: the serving cell decides.
        assertEquals(ImsVoice.NR, callTechnology(null, null, ImsVoice.LTE, nr = true))
        assertEquals(ImsVoice.LTE, callTechnology(null, null, ImsVoice.NR, nr = false))
        // Without a cell nothing but Wi-Fi or the other SIM is left.
        assertEquals(ImsVoice.WIFI, withoutCell(null))
        assertEquals(ImsVoice.WIFI, withoutCell(ImsVoice.LTE))
        assertEquals(ImsVoice.CROSS_SIM, withoutCell(ImsVoice.CROSS_SIM))
    }

    @Test
    fun accessNetworks() {
        fun access(value: String) = SipText(message("SIP/2.0 200 OK", "a", "1 INVITE", value)).access
        assertEquals(ImsVoice.WIFI, access("IEEE-802.11;i-wlan-node-id=ffffffffffff"))
        assertEquals(ImsVoice.WIFI, access("IEEE-802.11ac;country=RU"))
        assertEquals(ImsVoice.LTE, access("3GPP-E-UTRAN-FDD;utran-cell-id-3gpp=25001123456789ab"))
        assertEquals(ImsVoice.NR, access("3GPP-NR-TDD;nrcgi=262030000000001"))
        assertNull(access("3GPP-UTRAN-FDD;utran-cell-id-3gpp=2500112345678"))
        assertNull(SipText(message("SIP/2.0 200 OK", "a", "1 INVITE", null)).access)
    }

    @Test
    fun aCallTakesItsAccessFromThePhonesOwnMessages() {
        val tracker = VolteTracker()
        tracker.on(sip(message("INVITE tel:+79161234567 SIP/2.0", "w1", "1 INVITE", "IEEE-802.11"), up = true))
        assertEquals(ImsVoice.WIFI, tracker.of(0)!!.access)
        // One in a message to the phone is not its own.
        tracker.on(sip(message("SIP/2.0 200 OK", "w1", "1 INVITE", "3GPP-E-UTRAN-FDD"), up = false))
        assertEquals(ImsVoice.WIFI, tracker.of(0)!!.access)
        // A message without the header keeps it.
        tracker.on(sip(message("ACK sip:x SIP/2.0", "w1", "1 ACK", null), up = true))
        assertEquals(ImsVoice.WIFI, tracker.of(0)!!.access)
        // The handover to LTE: a re-INVITE naming the new access.
        tracker.on(sip(message("INVITE sip:x SIP/2.0", "w1", "2 INVITE", "3GPP-E-UTRAN-FDD;utran-cell-id-3gpp=25001123456789ab"), up = true))
        assertEquals(ImsVoice.LTE, tracker.of(0)!!.access)
    }

    private fun call(state: CallState, at: Long = 0) = VolteCall("a@b", "INVITE", null, state, false, emptyMap(), at, at)

    private fun stream(packets: Int) = RtpStream(1_000, packets, 1_650, 0, 1, 33, 100, 3.0, 16_000, 100, 0)

    @Test
    fun rtpIsTheCallersOrTheSimsItIsCountedFor() {
        val up = mapOf(0 to call(CallState.CONNECTED))
        assertTrue(ownsRtp(0, up, 60_000, bySim = false))
        assertFalse(ownsRtp(1, up, 60_000, bySim = true))
        // Its SIP told of the end: what still comes is not its.
        assertFalse(ownsRtp(0, mapOf(0 to call(CallState.ENDED)), 60_000, bySim = true))
        // No SIP heard, as when the app starts during a call.
        assertTrue(ownsRtp(0, emptyMap(), 60_000, bySim = true))
        assertFalse(ownsRtp(0, emptyMap(), 60_000, bySim = false))
        val talking = DiagStats(1_000, emptyList(), rtpDown = stream(50))
        assertTrue(inCall(0, emptyMap(), talking, 60_000, bySim = true))
        assertFalse(inCall(0, emptyMap(), talking.copy(rtpDown = null), 60_000, bySim = true))
        assertTrue(inCall(0, up, null, 60_000, bySim = false))
    }

    @Test
    fun theSdpNamesTheCodecOnceOneIsLeft() {
        val offer = call(CallState.CALLING).copy(codecs = mapOf(104 to "AMR-WB/16000", 102 to "AMR/8000", 101 to "telephone-event/16000"))
        assertNull(offer.agreedCodec)
        val answer = offer.copy(state = CallState.CONNECTED, codecs = mapOf(104 to "AMR-WB/16000", 110 to "amr-wb/16000", 101 to "telephone-event/16000"))
        assertEquals("AMR-WB", answer.agreedCodec)
        assertNull(answer.copy(state = CallState.ENDED).agreedCodec)
        assertNull(call(CallState.CONNECTED).agreedCodec)
    }

    @Test
    fun aKeptReadingHasTheCallOfNow() {
        val kept = DiagStats(1_000, emptyList(), lteRrcState = "Connected", rtpDown = stream(1), speech = SpeechCodecs("EVS-SWB 24.4", null))
        val now = DiagStats(1_000, emptyList(), rtpDown = stream(50), speech = SpeechCodecs("AMR-WB 23.85", "AMR-WB 23.85"))
        val both = kept.withCallOf(now)!!
        assertEquals("Connected 50 AMR-WB 23.85", "${both.lteRrcState} ${both.rtpDown!!.packets} ${both.speech!!.down}")
        // The kept call is over.
        assertNull(kept.withCallOf(null)!!.rtpDown)
        assertNull(kept.withCallOf(null)!!.speech)
        assertEquals("AMR-WB 23.85", null.withCallOf(now)!!.speech!!.up)
        assertNull(null.withCallOf(kept.copy(rtpDown = null, speech = null)))
    }
}
